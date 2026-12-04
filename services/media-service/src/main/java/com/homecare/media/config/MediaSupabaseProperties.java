package com.homecare.media.config;

import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "supabase")
public class MediaSupabaseProperties {

    @NotBlank
    private String url = "https://placeholder.supabase.co";

    @NotBlank
    private String secretKey = "placeholder-secret-key";
}
