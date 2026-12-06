package com.homecare.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.auth")
public class GatewayAuthProperties {
    private boolean blacklistFailClosed = false;
    private String jwtIssuer = "";
    private String jwtAudience = "";

    public boolean isBlacklistFailClosed() {
        return blacklistFailClosed;
    }

    public void setBlacklistFailClosed(boolean blacklistFailClosed) {
        this.blacklistFailClosed = blacklistFailClosed;
    }

    public String getJwtIssuer() {
        return jwtIssuer;
    }

    public void setJwtIssuer(String jwtIssuer) {
        this.jwtIssuer = jwtIssuer;
    }

    public String getJwtAudience() {
        return jwtAudience;
    }

    public void setJwtAudience(String jwtAudience) {
        this.jwtAudience = jwtAudience;
    }
}
