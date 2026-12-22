package io.mateu.workflow.security.headers;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Browser security headers every EventConductor web application sends
 * ({@code workflow.security.headers.*}). A header whose value is blank is not sent; a header the
 * application has already set (Spring Security, a controller) is left alone.
 */
@ConfigurationProperties(prefix = "workflow.security.headers")
public class SecurityHeadersProperties {

    /** Master switch. */
    private boolean enabled = true;

    /**
     * The Content-Security-Policy. {@code {script-sources}} is replaced by the origins of the https
     * modules registered under {@code forms.web-components}, so a registered web component loads;
     * {@code {frame-ancestors}} by {@link #frameAncestors}.
     */
    private String contentSecurityPolicy = "default-src 'self'; "
            + "script-src 'self'{script-sources}; "
            + "style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data: blob: https:; "
            + "font-src 'self' data:; "
            + "connect-src 'self'; "
            + "worker-src 'self' blob:; "
            + "manifest-src 'self'; "
            + "object-src 'none'; "
            + "base-uri 'self'; "
            + "form-action 'self'; "
            + "frame-ancestors {frame-ancestors}";

    /** Who may frame the pages (CSP {@code frame-ancestors}); {@code 'self'} by default. */
    private String frameAncestors = "'self'";

    /** Extra script origins, appended to the web-component ones (space separated). */
    private String extraScriptSources = "";

    private String permissionsPolicy = "camera=(), microphone=(), geolocation=(), payment=(), usb=(), "
            + "magnetometer=(), gyroscope=(), accelerometer=(), interest-cohort=()";

    private String referrerPolicy = "strict-origin-when-cross-origin";

    private String contentTypeOptions = "nosniff";

    private String crossOriginOpenerPolicy = "same-origin";

    /**
     * {@code same-site} rather than {@code same-origin}: a console behind one domain may fetch the
     * forms app's modules from a sibling host. Blank to send none.
     */
    private String crossOriginResourcePolicy = "same-site";

    /** Legacy X-Frame-Options, derived from frameAncestors when blank-able: SAMEORIGIN by default. */
    private String frameOptions = "SAMEORIGIN";

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getContentSecurityPolicy() { return contentSecurityPolicy; }
    public void setContentSecurityPolicy(String v) { this.contentSecurityPolicy = v; }
    public String getFrameAncestors() { return frameAncestors; }
    public void setFrameAncestors(String v) { this.frameAncestors = v; }
    public String getExtraScriptSources() { return extraScriptSources; }
    public void setExtraScriptSources(String v) { this.extraScriptSources = v; }
    public String getPermissionsPolicy() { return permissionsPolicy; }
    public void setPermissionsPolicy(String v) { this.permissionsPolicy = v; }
    public String getReferrerPolicy() { return referrerPolicy; }
    public void setReferrerPolicy(String v) { this.referrerPolicy = v; }
    public String getContentTypeOptions() { return contentTypeOptions; }
    public void setContentTypeOptions(String v) { this.contentTypeOptions = v; }
    public String getCrossOriginOpenerPolicy() { return crossOriginOpenerPolicy; }
    public void setCrossOriginOpenerPolicy(String v) { this.crossOriginOpenerPolicy = v; }
    public String getCrossOriginResourcePolicy() { return crossOriginResourcePolicy; }
    public void setCrossOriginResourcePolicy(String v) { this.crossOriginResourcePolicy = v; }
    public String getFrameOptions() { return frameOptions; }
    public void setFrameOptions(String v) { this.frameOptions = v; }
}
