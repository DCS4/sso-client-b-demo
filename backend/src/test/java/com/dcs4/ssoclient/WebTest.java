package com.dcs4.ssoclient;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 测试自带一份模拟配置，不依赖仓库根目录的 .env：
 * 外部人员下载代码后直接 mvn test 即可运行，不需要先准备真实客户端密钥。
 */
@SpringBootTest(properties = {
    "sso.base-url=http://127.0.0.1:19089/oauth2Server/oauth2",
    "sso.client-id=test-client",
    "sso.client-secret=test-secret",
    "sso.callback-url=http://127.0.0.1:18085/api/auth/callback",
    "sso.auth-mode=SSO_ONLY",
    "sso.require-external-account=false"
})
@AutoConfigureMockMvc
class WebTest {
  @Autowired MockMvc mvc;

  @Test
  void anonymousHasNoLocalUser() throws Exception {
    mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
  }

  @Test
  void pageCatalogIsPublicButContainsNoToken() throws Exception {
    mvc.perform(get("/api/pages"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].code").value("B_PAGE_01"))
        .andExpect(jsonPath("$[0].path").value("/pages/orders"));
  }

  @Test
  void localLogoutRequiresCsrf() throws Exception {
    mvc.perform(post("/api/auth/logout/system")).andExpect(status().isForbidden());
  }

  @Test
  void csrfTokenIsAvailable() throws Exception {
    mvc.perform(get("/api/csrf"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.token").isNotEmpty());
  }

  @Test
  void fixedCallbackWithoutStateKeepsItsBadRequestResponse() throws Exception {
    mvc.perform(get("/api/auth/callback"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("登录事务不存在、过期或已使用"));
  }

  @Test
  void globalLogoutRequiresCsrf() throws Exception {
    mvc.perform(post("/api/auth/logout/global")).andExpect(status().isForbidden());
  }

  @Test
  void globalLogoutWithCsrfReturnsSsoLogoutUrl() throws Exception {
    mvc.perform(post("/api/auth/logout/global").with(csrf()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.logoutUrl").isNotEmpty());
  }

  @Test
  void systemLogoutWithCsrfKeepsItsSummaryResponse() throws Exception {
    mvc.perform(post("/api/auth/logout/system").with(csrf()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.attempted").value(0))
        .andExpect(jsonPath("$.confirmed").value(0));
  }
}
