package com.homecare.common.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.common.error.DomainException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class MediaContentValidatorTest {

    @Test
    void validatesRealJpegAndComputesDimensionsAndSha256() throws Exception {
        byte[] jpeg = createImage("jpeg", 16, 12);

        MediaContentValidator.ValidatedMedia result =
                MediaContentValidator.validate(jpeg, MediaPurpose.PRIVATE_IMAGE);

        assertThat(result.detectedContentType()).isEqualTo("image/jpeg");
        assertThat(result.sizeBytes()).isEqualTo(jpeg.length);
        assertThat(result.width()).isEqualTo(16);
        assertThat(result.height()).isEqualTo(12);
        assertThat(result.sha256()).hasSize(64);
    }

    @Test
    void validatesRealPngAndValidPdfTrailer() throws Exception {
        byte[] png = createImage("png", 8, 8);
        byte[] pdf = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);

        assertThat(MediaContentValidator.validate(png, MediaPurpose.PUBLIC_IMAGE).detectedContentType())
                .isEqualTo("image/png");
        assertThat(MediaContentValidator.validate(pdf, MediaPurpose.PRIVATE_DOCUMENT).detectedContentType())
                .isEqualTo("application/pdf");
    }

    @Test
    void rejectsSpoofedExecutableBytesAndPdfOnImageOnlyPurpose() {
        byte[] exeSpoofedAsJpg = "MZ\u0090\u0000FAKE_EXE_PAYLOAD".getBytes(StandardCharsets.US_ASCII);
        byte[] pdf = "%PDF-1.7\n%%EOF".getBytes(StandardCharsets.US_ASCII);

        assertThatThrownBy(() -> MediaContentValidator.validate(exeSpoofedAsJpg, MediaPurpose.PRIVATE_DOCUMENT))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("signature");

        assertThatThrownBy(() -> MediaContentValidator.validate(pdf, MediaPurpose.PUBLIC_IMAGE))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("application/pdf");
    }

    @Test
    void rejectsTruncatedPdfAndCorruptedImageAndOversizedWebp() {
        byte[] truncatedPdf = "%PDF-1.7\n1 0 obj\n".getBytes(StandardCharsets.US_ASCII);
        byte[] corruptJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10};
        byte[] hugeWebpHeader = createVp8xWebpHeader(9000, 9000);

        assertThatThrownBy(() -> MediaContentValidator.validate(truncatedPdf, MediaPurpose.PRIVATE_DOCUMENT))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("%%EOF");

        assertThatThrownBy(() -> MediaContentValidator.validate(corruptJpeg, MediaPurpose.PRIVATE_IMAGE))
                .isInstanceOf(DomainException.class);

        assertThatThrownBy(() -> MediaContentValidator.validate(hugeWebpHeader, MediaPurpose.PUBLIC_AVATAR))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("dimensions");
    }

    @Test
    void normalizesLegacyBusinessPurposesToCanonicalTechnicalPolicies() {
        assertThat(MediaPurpose.fromString("ORG_LEGAL_EVIDENCE")).isEqualTo(MediaPurpose.PRIVATE_DOCUMENT);
        assertThat(MediaPurpose.fromString("DISPUTE_EVIDENCE")).isEqualTo(MediaPurpose.PRIVATE_EVIDENCE);
        assertThat(MediaPurpose.fromString("WARRANTY_EVIDENCE")).isEqualTo(MediaPurpose.PRIVATE_EVIDENCE);
        assertThat(MediaPurpose.fromString("BOOKING_WORK_EVIDENCE")).isEqualTo(MediaPurpose.PRIVATE_IMAGE);
        assertThat(MediaPurpose.fromString("SERVICE_REQUEST_ATTACHMENT")).isEqualTo(MediaPurpose.PRIVATE_IMAGE);
        assertThat(MediaPurpose.fromString("CATALOG_PRODUCT_IMAGE")).isEqualTo(MediaPurpose.PUBLIC_IMAGE);
        assertThat(MediaPurpose.fromString("ORG_LOGO")).isEqualTo(MediaPurpose.PUBLIC_AVATAR);
        assertThat(MediaPurpose.fromString("PUBLIC_IMAGE")).isEqualTo(MediaPurpose.PUBLIC_IMAGE);
    }

    @Test
    void preservesFiveMibLimitOnPrivateEvidenceWhileDocumentAllowsTenMib() {
        byte[] sixMibPdfHeader = new byte[6 * 1024 * 1024];
        byte[] prefix = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
        byte[] suffix = "\n%%EOF\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(prefix, 0, sixMibPdfHeader, 0, prefix.length);
        System.arraycopy(suffix, 0, sixMibPdfHeader, sixMibPdfHeader.length - suffix.length, suffix.length);

        assertThat(MediaPurpose.PRIVATE_EVIDENCE.maxSizeBytes()).isEqualTo(5L * 1024 * 1024);
        assertThat(MediaPurpose.PRIVATE_EVIDENCE.defaultBucket()).isEqualTo("booking-work-evidence");
        assertThatThrownBy(() -> MediaContentValidator.validate(sixMibPdfHeader, MediaPurpose.PRIVATE_EVIDENCE))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("exceeds maximum");
        assertThat(MediaContentValidator.validate(sixMibPdfHeader, MediaPurpose.PRIVATE_DOCUMENT).detectedContentType())
                .isEqualTo("application/pdf");
    }

    private static byte[] createImage(String format, int width, int height) throws Exception {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, format, out);
        return out.toByteArray();
    }

    private static byte[] createVp8xWebpHeader(int width, int height) {
        int wMinus1 = width - 1;
        int hMinus1 = height - 1;
        byte[] data = new byte[30];
        data[0] = 'R';
        data[1] = 'I';
        data[2] = 'F';
        data[3] = 'F';
        data[8] = 'W';
        data[9] = 'E';
        data[10] = 'B';
        data[11] = 'P';
        data[12] = 'V';
        data[13] = 'P';
        data[14] = '8';
        data[15] = 'X';
        data[24] = (byte) (wMinus1 & 0xFF);
        data[25] = (byte) ((wMinus1 >> 8) & 0xFF);
        data[26] = (byte) ((wMinus1 >> 16) & 0xFF);
        data[27] = (byte) (hMinus1 & 0xFF);
        data[28] = (byte) ((hMinus1 >> 8) & 0xFF);
        data[29] = (byte) ((hMinus1 >> 16) & 0xFF);
        return data;
    }
}
