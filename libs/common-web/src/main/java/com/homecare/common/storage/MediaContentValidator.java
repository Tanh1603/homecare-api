package com.homecare.common.storage;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/**
 * Validates actual uploaded bytes against magic-byte signatures, PDF trailers,
 * and safe ImageReader dimension/pixel-bomb bounds before full decoding.
 */
public final class MediaContentValidator {

    private MediaContentValidator() {
    }

    public record ValidatedMedia(
            String detectedContentType,
            long sizeBytes,
            Integer width,
            Integer height,
            String sha256) {
    }

    public static ValidatedMedia validate(byte[] bytes, MediaPurpose purpose) {
        if (bytes == null || bytes.length == 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Uploaded media file is empty.");
        }
        if (bytes.length > purpose.maxSizeBytes()) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "File size " + bytes.length + " exceeds maximum " + purpose.maxSizeBytes() + " bytes.");
        }

        String detected = detectMimeType(bytes);
        if (detected == null || !purpose.allowedMimeTypes().contains(detected)) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "File content signature is not allowed for purpose " + purpose.name()
                            + (detected != null ? " (detected: " + detected + ")" : ""));
        }

        Integer width = null;
        Integer height = null;
        if ("application/pdf".equals(detected)) {
            validatePdfTrailer(bytes);
        } else if ("image/webp".equals(detected)) {
            int[] dims = parseWebpDimensions(bytes);
            assertDimensionsWithinBounds(dims[0], dims[1], purpose);
            width = dims[0];
            height = dims[1];
        } else {
            int[] dims = validateImageWithReader(bytes, detected, purpose);
            width = dims[0];
            height = dims[1];
        }

        return new ValidatedMedia(detected, bytes.length, width, height, sha256Hex(bytes));
    }

    public static String detectMimeType(byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89
                && bytes[1] == 'P'
                && bytes[2] == 'N'
                && bytes[3] == 'G'
                && (bytes[4] & 0xFF) == 0x0D
                && (bytes[5] & 0xFF) == 0x0A
                && (bytes[6] & 0xFF) == 0x1A
                && (bytes[7] & 0xFF) == 0x0A) {
            return "image/png";
        }
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        if (bytes.length >= 5
                && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F' && bytes[4] == '-') {
            return "application/pdf";
        }
        return null;
    }

    private static void validatePdfTrailer(byte[] bytes) {
        int start = Math.max(0, bytes.length - 2048);
        String tail = new String(bytes, start, bytes.length - start, StandardCharsets.US_ASCII);
        if (!tail.contains("%%EOF")) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "PDF document appears truncated or missing %%EOF trailer.");
        }
    }

    private static int[] validateImageWithReader(byte[] bytes, String detectedMime, MediaPurpose purpose) {
        String expectedFormat = "image/png".equals(detectedMime) ? "png" : "jpeg";
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(expectedFormat);
            if (iis == null || !readers.hasNext()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Unsupported image decoder for " + detectedMime);
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                assertDimensionsWithinBounds(width, height, purpose);
                if (reader.read(0) == null) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Uploaded image cannot be decoded.");
                }
                return new int[]{width, height};
            } finally {
                reader.dispose();
            }
        } catch (DomainException ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Uploaded image is corrupted or unreadable.");
        }
    }

    private static int[] parseWebpDimensions(byte[] bytes) {
        if (bytes.length < 30) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Invalid WebP header.");
        }
        String chunk = new String(bytes, 12, 4, StandardCharsets.US_ASCII);
        return switch (chunk) {
            case "VP8 " -> {
                if (bytes.length < 30
                        || (bytes[23] & 0xFF) != 0x9D
                        || (bytes[24] & 0xFF) != 0x01
                        || (bytes[25] & 0xFF) != 0x2A) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Invalid VP8 WebP frame header.");
                }
                int w = (bytes[26] & 0xFF) | ((bytes[27] & 0x3F) << 8);
                int h = (bytes[28] & 0xFF) | ((bytes[29] & 0x3F) << 8);
                yield new int[]{w, h};
            }
            case "VP8L" -> {
                if ((bytes[20] & 0xFF) != 0x2F) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Invalid VP8L WebP header.");
                }
                int b1 = bytes[21] & 0xFF;
                int b2 = bytes[22] & 0xFF;
                int b3 = bytes[23] & 0xFF;
                int b4 = bytes[24] & 0xFF;
                int w = 1 + (b1 | ((b2 & 0x3F) << 8));
                int h = 1 + ((b2 >> 6) | (b3 << 2) | ((b4 & 0x0F) << 10));
                yield new int[]{w, h};
            }
            case "VP8X" -> {
                int w = 1 + ((bytes[24] & 0xFF) | ((bytes[25] & 0xFF) << 8) | ((bytes[26] & 0xFF) << 16));
                int h = 1 + ((bytes[27] & 0xFF) | ((bytes[28] & 0xFF) << 8) | ((bytes[29] & 0xFF) << 16));
                yield new int[]{w, h};
            }
            default -> throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Unsupported WebP chunk: " + chunk);
        };
    }

    private static void assertDimensionsWithinBounds(int width, int height, MediaPurpose purpose) {
        if (width <= 0 || height <= 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Image dimensions must be positive.");
        }
        if (width > purpose.maxWidth() || height > purpose.maxHeight()) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Image dimensions " + width + "x" + height + " exceed limit "
                            + purpose.maxWidth() + "x" + purpose.maxHeight() + ".");
        }
        long pixels = (long) width * (long) height;
        if (pixels > purpose.maxPixels()) {
            throw new DomainException(
                    CommonErrorCode.VALIDATION_FAILED,
                    "Image pixel count " + pixels + " exceeds limit " + purpose.maxPixels() + ".");
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
