package com.axonlink.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 安全与认证模块配置（LDAP B 档）。
 *
 * <p>绑定 application.yml 中 {@code axon-link.security.*} 节点。
 *
 * <p>本类不放 {@code @ConditionalOnProperty}：即使 {@code enabled=false}，
 * 仍然可以被注入到管理端 / 调试端读取配置；真正决定 Security 是否装配的
 * 是 {@link SecurityConfig} 上的 {@code @ConditionalOnProperty}。
 *
 * <p>命名风格与项目其它 properties 类（{@code Neo4jConfig}、{@code DaoIndexAnalysisProperties}、
 * {@code FlowtranConfig}）保持一致：{@code @Configuration} + {@code @ConfigurationProperties}，
 * 不额外加 {@code @Component} / {@code @EnableConfigurationProperties}。
 */
@Configuration
@ConfigurationProperties(prefix = "axon-link.security")
public class SecurityProperties {

    /** 灰度开关，默认 false。false 时 Security 整套不装配，所有 /api/** 仍开放（向后兼容）。 */
    private boolean enabled = false;

    /** 开启登录保护时，允许匿名 GET 查询 MCP 链路视图、节点、影响交易及源码片段。随仓 YAML 显式开启。 */
    private boolean permitAnonymousChainQueries;

    /** LDAP 用户搜索 base（相对 spring.ldap.base），例如 {@code OU=Users}。 */
    private String userSearchBase = "OU=Users";

    /**
     * LDAP 用户搜索 filter。{@code {0}} 会被替换为登录用户名。
     * <ul>
     *   <li>AD：{@code (sAMAccountName={0})}</li>
     *   <li>OpenLDAP：{@code (uid={0})}</li>
     * </ul>
     */
    private String userSearchFilter = "(sAMAccountName={0})";

    /** 组搜索 base（预留，B 档不读组，未来 C 档接口级 RBAC 使用）。 */
    private String groupSearchBase = "OU=Groups";

    /** 组搜索 filter（预留，B 档不读组）。 */
    private String groupSearchFilter = "(member={0})";

    /** 会话超时（分钟），默认 120。当前依赖 Spring Boot 默认 session，预留字段供未来扩展。 */
    private int sessionTimeoutMinutes = 120;

    /** UIAS（行内统一认证）配置（增强 v2）。 */
    private UiasConfig uias = new UiasConfig();

    /** AD（Active Directory）标准认证配置（增强 v3）。 */
    private AdConfig ad = new AdConfig();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public boolean isPermitAnonymousChainQueries() { return permitAnonymousChainQueries; }
    public void setPermitAnonymousChainQueries(boolean permitAnonymousChainQueries) {
        this.permitAnonymousChainQueries = permitAnonymousChainQueries;
    }

    public String getUserSearchBase() { return userSearchBase; }
    public void setUserSearchBase(String userSearchBase) { this.userSearchBase = userSearchBase; }

    public String getUserSearchFilter() { return userSearchFilter; }
    public void setUserSearchFilter(String userSearchFilter) { this.userSearchFilter = userSearchFilter; }

    public String getGroupSearchBase() { return groupSearchBase; }
    public void setGroupSearchBase(String groupSearchBase) { this.groupSearchBase = groupSearchBase; }

    public String getGroupSearchFilter() { return groupSearchFilter; }
    public void setGroupSearchFilter(String groupSearchFilter) { this.groupSearchFilter = groupSearchFilter; }

    public int getSessionTimeoutMinutes() { return sessionTimeoutMinutes; }
    public void setSessionTimeoutMinutes(int sessionTimeoutMinutes) {
        this.sessionTimeoutMinutes = sessionTimeoutMinutes;
    }

    public UiasConfig getUias() { return uias; }
    public void setUias(UiasConfig uias) { this.uias = uias; }

    public AdConfig getAd() { return ad; }
    public void setAd(AdConfig ad) { this.ad = ad; }

    /**
     * AD（Active Directory）标准认证配置（增强 v3）。
     *
     * <p>对应 yml：{@code axon-link.security.ad.*}
     * <p>用 Spring 标准 {@code ActiveDirectoryLdapAuthenticationProvider} 替换原自研
     * SpdbLdapAuthenticationProvider；默认值与原硬编码一致（domain=hdq.spdb.com /
     * url=ldap://10.200.63.55:3268 / 标准 AD UPN searchFilter），可经 ENV 覆盖。
     */
    public static class AdConfig {
        /** AD 域，例 hdq.spdb.com；登录时 username 不带 @域 会自动补。 */
        private String domain = "hdq.spdb.com";
        /** AD LDAP URL，例 ldap://10.200.63.55:3268（3268=全局编录 GC 端口）。 */
        private String url = "ldap://10.200.63.55:3268";
        /** 用户搜索 filter，{0} 替换为完整 UPN（user@domain）。默认走 AD userPrincipalName。 */
        private String searchFilter = "(&(objectClass=user)(userPrincipalName={0}))";

        public String getDomain() { return domain; }
        public void setDomain(String domain) { this.domain = domain; }
        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getSearchFilter() { return searchFilter; }
        public void setSearchFilter(String searchFilter) { this.searchFilter = searchFilter; }
    }

    /**
     * UIAS（行内统一认证）配置。
     *
     * <p>对应 yml：{@code axon-link.security.uias.*}
     * <p>SDK 未接入时 enabled 保持 false；前端不显「统一认证登录」Tab。
     * 真接入 SDK 时由运维配 {@code sdk-url} + {@code sso-target} 即生效。
     */
    public static class UiasConfig {
        /** UIAS 总开关。默认 false（SDK 未接前关，前端不显该 Tab）。 */
        private boolean enabled = false;
        /** UIAS SDK 跳转地址（即 SDK getRedirectUrl()）。 */
        private String sdkUrl = "";
        /** UIAS SSO target 参数。 */
        private String ssoTarget = "";
        /** SDK 在 session 里塞「已认证工号」时使用的 key。默认 uiasEmpNo。 */
        private String sessionEmpnoKey = "uiasEmpNo";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getSdkUrl() { return sdkUrl; }
        public void setSdkUrl(String sdkUrl) { this.sdkUrl = sdkUrl; }
        public String getSsoTarget() { return ssoTarget; }
        public void setSsoTarget(String ssoTarget) { this.ssoTarget = ssoTarget; }
        public String getSessionEmpnoKey() { return sessionEmpnoKey; }
        public void setSessionEmpnoKey(String sessionEmpnoKey) { this.sessionEmpnoKey = sessionEmpnoKey; }
    }
}
