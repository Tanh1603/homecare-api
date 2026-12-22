package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.common.error.DomainException;
import org.junit.jupiter.api.Test;

class DirectThumbnailUrlTest {

    @Test
    void acceptsValidHttpAndHttpsUrlsAndTrimsWhitespace() {
        assertThat(ServiceCategoryService.validateDirectThumbnailUrl(
                "  https://live.staticflickr.com/3817/13240863044_9666771630_b.jpg  ", 1024))
                .isEqualTo("https://live.staticflickr.com/3817/13240863044_9666771630_b.jpg");
        assertThat(ServiceCategoryService.validateDirectThumbnailUrl("http://cdn.example.com/a.png", 1024))
                .isEqualTo("http://cdn.example.com/a.png");
    }

    @Test
    void returnsNullForNullOrBlank() {
        assertThat(ServiceCategoryService.validateDirectThumbnailUrl(null, 1024)).isNull();
        assertThat(ServiceCategoryService.validateDirectThumbnailUrl("   ", 1024)).isNull();
    }

    @Test
    void rejectsNonHttpSchemesAndMissingHost() {
        assertThatThrownBy(() -> ServiceCategoryService.validateDirectThumbnailUrl("javascript:alert(1)", 1024))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> ServiceCategoryService.validateDirectThumbnailUrl("ftp://example.com/a.jpg", 1024))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> ServiceCategoryService.validateDirectThumbnailUrl("https:///no-host.jpg", 1024))
                .isInstanceOf(DomainException.class);
    }

    @Test
    void rejectsUrlsExceedingMaxLength() {
        String tooLong = "https://example.com/" + "a".repeat(1020);
        assertThatThrownBy(() -> ServiceCategoryService.validateDirectThumbnailUrl(tooLong, 1024))
                .isInstanceOf(DomainException.class);
    }
}
