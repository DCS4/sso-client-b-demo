package com.dcs4.ssoclient.auth;

import com.dcs4.ssoclient.config.SsoConfig;
import com.dcs4.ssoclient.sso.SsoGateway;
import com.dcs4.ssoclient.auth.PageCatalog.Page;
import com.dcs4.ssoclient.sso.SsoGateway.SsoClientException;
import com.dcs4.ssoclient.sso.SsoModels.ActiveTokenData;
import com.dcs4.ssoclient.sso.SsoModels.StoredToken;
import com.dcs4.ssoclient.sso.SsoModels.TokenData;
import com.dcs4.ssoclient.sso.SsoModels.UserInfo;
import java.net.URI;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.web.server.ResponseStatusException;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 等价整理回归：固定回调、服务端状态、实时校验、刷新成对替换及失败关闭。 */
class PageAccessServiceTest {
  private static final String USER_ATTRIBUTE = PageAccessService.class.getName() + ".user";
  private static final String LOCAL_USER_ID_ATTRIBUTE = PageAccessService.class.getName() + ".localUserId";
  private SsoGateway gateway;
  private SsoConfig config;
  private LoginStateStore states;
  private PageTokenStore tokens;
  private PageAccessService access;
  private Page page;

  @BeforeEach
  void setUp() {
    gateway = mock(SsoGateway.class);
    config = mock(SsoConfig.class);
    when(config.isPageControlled()).thenReturn(true);
    when(config.getClientId()).thenReturn("client-b");
    when(config.tokenKey(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
    states = new LoginStateStore();
    tokens = new PageTokenStore();
    access = new PageAccessService(config, gateway, states, tokens, new SessionLocks(),
        localUserId -> "108".equals(localUserId));
    page = new PageCatalog().requireByCode("B_PAGE_01");
  }

  @Test
  void noTokenRedirectsWithOneTimeStateAndServerRegisteredTarget() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    PageAccessService.AccessResult decision = access.enter(request, page);

    assertFalse(decision.isAllowed());
    assertEquals(URI.create("http://sso.example.test/authorize"), decision.getRedirect());
    ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
    verify(gateway).authorizeUrl(state.capture(), eq(page.getCode()));
    assertEquals(page.getPath(), states.consume(request.getSession(), state.getValue()).getTargetPath());
    assertNull(states.consume(request.getSession(), state.getValue()));
  }

  @Test
  void cachedTokenIsCheckedOnEveryPageRequest() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    tokens.put(request.getSession(), page.getCode(), new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L));
    signIn(request.getSession(), "user-1");
    when(gateway.checkAccessToken("old", page.getCode())).thenReturn(active("user-1"));

    assertTrue(access.enter(request, page).isAllowed());
    assertTrue(access.enter(request, page).isAllowed());
    verify(gateway, times(2)).checkAccessToken("old", page.getCode());
    verify(gateway, never()).authorizeUrl(anyString(), anyString());
  }

  @Test
  void homepageCountsOnlyTokensStillAcceptedBySso() {
    // 远端撤销两页后，只重新授权订单页，首页计数应从 0 变成 1。
    MockHttpSession session = new MockHttpSession();
    long now = System.currentTimeMillis() / 1000L;
    TokenData reportToken = token("report-old", "refresh-report");
    reportToken.setPageCode("B_PAGE_02");
    tokens.put(session, "B_PAGE_01", new StoredToken(token("order-old", "refresh-order"), now));
    tokens.put(session, "B_PAGE_02", new StoredToken(reportToken, now));
    when(gateway.checkAccessToken("order-old", "B_PAGE_01")).thenReturn(new ActiveTokenData());
    when(gateway.checkAccessToken("report-old", "B_PAGE_02")).thenReturn(new ActiveTokenData());

    assertEquals(Integer.valueOf(0), access.countValidAccessTokens(session));

    tokens.put(session, "B_PAGE_01", new StoredToken(token("order-new", "refresh-new"), now));
    when(gateway.checkAccessToken("order-new", "B_PAGE_01")).thenReturn(active("user-1"));
    assertEquals(Integer.valueOf(1), access.countValidAccessTokens(session));
    assertEquals(2, tokens.size(session));
    verify(gateway, never()).refresh(anyString());
    verify(gateway, never()).authorizeUrl(anyString(), anyString());
  }

  @Test
  void homepageReportsUnknownWhenSsoIsUnavailable() {
    // SSO 通信故障时保留缓存，首页不能用缓存条数或 0 冒充校验结果。
    MockHttpSession session = new MockHttpSession();
    StoredToken cached = new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L);
    tokens.put(session, page.getCode(), cached);
    when(gateway.checkAccessToken("old", page.getCode()))
        .thenThrow(new SsoClientException("SSO unavailable", true));

    assertNull(access.countValidAccessTokens(session));
    assertSame(cached, tokens.get(session, page.getCode()));
    verify(gateway, never()).refresh(anyString());
    verify(gateway, never()).authorizeUrl(anyString(), anyString());
  }

  @Test
  void expiredAccessUsesRefreshOnceAndReplacesBothTokens() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    tokens.put(request.getSession(), page.getCode(), new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L));
    signIn(request.getSession(), "user-1");
    when(gateway.checkAccessToken("old", page.getCode())).thenReturn(new ActiveTokenData());
    when(gateway.refresh("refresh-old")).thenReturn(token("new", "refresh-new"));
    when(gateway.checkAccessToken("new", page.getCode())).thenReturn(active("user-1"));

    assertTrue(access.enter(request, page).isAllowed());
    StoredToken replacement = tokens.get(request.getSession(), page.getCode());
    assertEquals("new", replacement.getAccessToken());
    assertEquals("refresh-new", replacement.getRefreshToken());
    verify(gateway, times(1)).refresh("refresh-old");
    verify(gateway).checkAccessToken("new", page.getCode());
  }

  /** 同一会话并发请求同时发现令牌失效时，只允许一个线程刷新，其他线程复用新令牌。 */
  @Test
  void concurrentExpiredRequestsRefreshOnlyOnceAndBothSucceed() throws Exception {
    MockHttpSession session = new MockHttpSession();
    MockHttpServletRequest firstRequest = new MockHttpServletRequest();
    firstRequest.setSession(session);
    MockHttpServletRequest secondRequest = new MockHttpServletRequest();
    secondRequest.setSession(session);
    StoredToken old = new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L);
    tokens.put(session, page.getCode(), old);
    signIn(session, "user-1");

    // 两个线程都先各自完成一次快路径校验（返回失效），再同时去抢刷新锁
    CountDownLatch bothChecked = new CountDownLatch(2);
    when(gateway.checkAccessToken("old", page.getCode())).thenAnswer(invocation -> {
      bothChecked.countDown();
      return new ActiveTokenData();
    });
    // 第一个拿到刷新锁的线程卡在 /token 上，模拟刷新期间的耗时
    CountDownLatch refreshStarted = new CountDownLatch(1);
    CountDownLatch allowRefreshFinish = new CountDownLatch(1);
    when(gateway.refresh("refresh-old")).thenAnswer(invocation -> {
      refreshStarted.countDown();
      allowRefreshFinish.await(5, TimeUnit.SECONDS);
      return token("new", "refresh-new");
    });
    when(gateway.checkAccessToken("new", page.getCode())).thenReturn(active("user-1"));

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<PageAccessService.AccessResult> first = pool.submit(() -> access.enter(firstRequest, page));
      assertTrue(refreshStarted.await(5, TimeUnit.SECONDS));
      Future<PageAccessService.AccessResult> second = pool.submit(() -> access.enter(secondRequest, page));
      assertTrue(bothChecked.await(5, TimeUnit.SECONDS));
      allowRefreshFinish.countDown();

      assertTrue(first.get(5, TimeUnit.SECONDS).isAllowed());
      assertTrue(second.get(5, TimeUnit.SECONDS).isAllowed());
    } finally {
      pool.shutdownNow();
    }

    // 一次性 refresh_token 只被消费一次，两个请求都拿到同一对新令牌
    verify(gateway, times(1)).refresh("refresh-old");
    StoredToken replacement = tokens.get(session, page.getCode());
    assertEquals("new", replacement.getAccessToken());
    assertEquals("refresh-new", replacement.getRefreshToken());
  }

  /** 回调 changeSessionId() 期间并发刷新：锁跟着会话走，同一个 refresh_token 只能被消费一次。 */
  @Test
  void refreshStillSingleFlightWhenSessionIdChanges() throws Exception {
    MockHttpSession session = new MockHttpSession();
    MockHttpServletRequest firstRequest = new MockHttpServletRequest();
    firstRequest.setSession(session);
    MockHttpServletRequest secondRequest = new MockHttpServletRequest();
    secondRequest.setSession(session);
    String oldSessionId = session.getId();
    StoredToken old = new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L);
    tokens.put(session, page.getCode(), old);
    signIn(session, "user-1");

    CountDownLatch bothChecked = new CountDownLatch(2);
    when(gateway.checkAccessToken("old", page.getCode())).thenAnswer(invocation -> {
      bothChecked.countDown();
      return new ActiveTokenData();
    });
    CountDownLatch refreshStarted = new CountDownLatch(1);
    CountDownLatch allowRefreshFinish = new CountDownLatch(1);
    when(gateway.refresh("refresh-old")).thenAnswer(invocation -> {
      refreshStarted.countDown();
      allowRefreshFinish.await(5, TimeUnit.SECONDS);
      return token("new", "refresh-new");
    });
    when(gateway.checkAccessToken("new", page.getCode())).thenReturn(active("user-1"));

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<PageAccessService.AccessResult> first = pool.submit(() -> access.enter(firstRequest, page));
      assertTrue(refreshStarted.await(5, TimeUnit.SECONDS));
      // 模拟并发回调执行 changeSessionId()：会话编号变了，锁必须还是同一把
      secondRequest.changeSessionId();
      assertNotEquals(oldSessionId, session.getId());
      Future<PageAccessService.AccessResult> second = pool.submit(() -> access.enter(secondRequest, page));
      assertTrue(bothChecked.await(5, TimeUnit.SECONDS));
      allowRefreshFinish.countDown();

      assertTrue(first.get(5, TimeUnit.SECONDS).isAllowed());
      assertTrue(second.get(5, TimeUnit.SECONDS).isAllowed());
    } finally {
      pool.shutdownNow();
    }

    verify(gateway, times(1)).refresh("refresh-old");
    assertEquals("new", tokens.get(session, page.getCode()).getAccessToken());
  }

  /** 校验期间换了账号：原请求必须终止，不能以新账号身份继续执行，也不能清掉新账号的授权。 */
  @Test
  void requestInFlightDoesNotContinueAsNewAccountAfterSwitch() throws Exception {
    MockHttpSession session = new MockHttpSession();
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setSession(session);
    StoredToken first = new StoredToken(token("access-1", "refresh-1"), System.currentTimeMillis() / 1000L);
    tokens.put(session, page.getCode(), first);
    signIn(session, "user-1");

    CountDownLatch checkStarted = new CountDownLatch(1);
    CountDownLatch allowCheckFinish = new CountDownLatch(1);
    when(gateway.checkAccessToken("access-1", page.getCode())).thenAnswer(invocation -> {
      checkStarted.countDown();
      allowCheckFinish.await(5, TimeUnit.SECONDS);
      return active("user-1");
    });
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<PageAccessService.AccessResult> inFlight = pool.submit(() -> access.enter(request, page));
      assertTrue(checkStarted.await(5, TimeUnit.SECONDS));
      // 另一个标签页完成 user-2 登录：会话身份与令牌都换成 user-2
      TokenData secondData = token("access-2", "refresh-2");
      secondData.setOpenid("user-2");
      tokens.put(session, page.getCode(), new StoredToken(secondData, System.currentTimeMillis() / 1000L));
      signIn(session, "user-2");
      allowCheckFinish.countDown();

      PageAccessService.AccessResult decision = inFlight.get(5, TimeUnit.SECONDS);
      assertFalse(decision.isAllowed());
      assertEquals(URI.create("http://sso.example.test/authorize"), decision.getRedirect());
    } finally {
      pool.shutdownNow();
    }
    verify(gateway, never()).refresh(anyString());
    assertEquals("access-2", tokens.get(session, page.getCode()).getAccessToken());
    assertEquals("user-2", access.currentUser(session).getId());
  }

  /**
   * 旧请求检查本地账号时，另一个标签页已用新本地账号登录：
   * 旧请求可以失败，但只能拒绝自己，不能把新账号刚建立的授权和身份清掉。
   */
  @Test
  void disabledLocalAccountCheckDoesNotClearNewlyEstablishedLogin() throws Exception {
    when(config.isPageControlled()).thenReturn(false);
    when(config.isExternalAccountRequired()).thenReturn(true);
    when(config.tokenKey(anyString())).thenReturn("__SSO_ONLY__");
    CountDownLatch checkingOld = new CountDownLatch(1);
    CountDownLatch allowCheckFinish = new CountDownLatch(1);
    LocalAccountDirectory directory = id -> {
      if ("108".equals(id)) {
        checkingOld.countDown();
        try {
          allowCheckFinish.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
        return false;                       // 108 已停用
      }
      return "208".equals(id);
    };
    PageAccessService boundAccess = new PageAccessService(
        config, gateway, states, tokens, new SessionLocks(), directory);
    MockHttpSession session = new MockHttpSession();
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setSession(session);
    TokenData first = token("access-1", "refresh-1");
    first.setPageCode(null);
    tokens.put(session, "__SSO_ONLY__", new StoredToken(first, System.currentTimeMillis() / 1000L));
    signIn(session, "user-1");
    session.setAttribute(LOCAL_USER_ID_ATTRIBUTE, "108");
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<PageAccessService.AccessResult> oldRequest = pool.submit(() -> boundAccess.enter(request, page));
      assertTrue(checkingOld.await(5, TimeUnit.SECONDS));
      // 另一个标签页完成新账号登录：平台用户、本地账号、令牌一起换成 user-2 / 208
      TokenData second = token("access-2", "refresh-2");
      second.setPageCode(null);
      second.setOpenid("user-2");
      tokens.put(session, "__SSO_ONLY__", new StoredToken(second, System.currentTimeMillis() / 1000L));
      signIn(session, "user-2");
      session.setAttribute(LOCAL_USER_ID_ATTRIBUTE, "208");
      allowCheckFinish.countDown();

      PageAccessService.AccessResult decision = oldRequest.get(5, TimeUnit.SECONDS);
      assertFalse(decision.isAllowed());
    } finally {
      pool.shutdownNow();
    }
    assertEquals("user-2", boundAccess.currentUser(session).getId());
    assertEquals("208", boundAccess.currentLocalUserId(session));
    assertEquals("access-2", tokens.get(session, "__SSO_ONLY__").getAccessToken());
    verify(gateway, never()).refresh(anyString());
  }

  /**
   * 刷新成功、释放刷新锁之后，用户刚好退出了当前页面：令牌已被删除，
   * 即使平台用户身份还在，这个请求也不能再放行。
   */
  @Test
  void pageLogoutAfterSuccessfulRefreshStopsRequest() {
    PageTokenStore spyTokens = spy(new PageTokenStore());
    PageAccessService service = new PageAccessService(config, gateway, states, spyTokens,
        new SessionLocks(), localUserId -> "108".equals(localUserId));
    MockHttpSession session = new MockHttpSession();
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setSession(session);
    spyTokens.put(session, page.getCode(),
        new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L));
    signIn(session, "user-1");
    when(gateway.checkAccessToken("old", page.getCode())).thenReturn(new ActiveTokenData());
    when(gateway.refresh("refresh-old")).thenReturn(token("new", "refresh-new"));
    when(gateway.checkAccessToken("new", page.getCode())).thenReturn(active("user-1"));
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");
    // 刷新把新令牌写回会话后，模拟并发执行的“退出当前页面”把令牌删除（平台用户身份保留）
    doAnswer(invocation -> {
      invocation.callRealMethod();
      spyTokens.remove(session, page.getCode());
      return null;
    }).when(spyTokens).put(eq(session), eq(page.getCode()), any(StoredToken.class));

    PageAccessService.AccessResult decision = service.enter(request, page);

    assertFalse(decision.isAllowed());
    assertEquals(URI.create("http://sso.example.test/authorize"), decision.getRedirect());
    assertNull(spyTokens.get(session, page.getCode()));
    assertEquals("user-1", service.currentUser(session).getId());
    verify(gateway, times(1)).refresh("refresh-old");
  }

  /** 校验期间页面被退出：令牌已删除，原请求即使拿到有效校验结果也不能再放行。 */
  @Test
  void pageLogoutDuringInFlightCheckStopsRequest() throws Exception {
    MockHttpSession session = new MockHttpSession();
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setSession(session);
    StoredToken first = new StoredToken(token("access-1", "refresh-1"), System.currentTimeMillis() / 1000L);
    tokens.put(session, page.getCode(), first);
    signIn(session, "user-1");

    CountDownLatch checkStarted = new CountDownLatch(1);
    CountDownLatch allowCheckFinish = new CountDownLatch(1);
    when(gateway.checkAccessToken("access-1", page.getCode())).thenAnswer(invocation -> {
      checkStarted.countDown();
      allowCheckFinish.await(5, TimeUnit.SECONDS);
      return active("user-1");
    });
    when(gateway.logout("access-1")).thenReturn(true);
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<PageAccessService.AccessResult> inFlight = pool.submit(() -> access.enter(request, page));
      assertTrue(checkStarted.await(5, TimeUnit.SECONDS));
      assertTrue(access.logoutPage(session, page.getCode()));
      allowCheckFinish.countDown();

      PageAccessService.AccessResult decision = inFlight.get(5, TimeUnit.SECONDS);
      assertFalse(decision.isAllowed());
      assertEquals(URI.create("http://sso.example.test/authorize"), decision.getRedirect());
    } finally {
      pool.shutdownNow();
    }
    verify(gateway, never()).refresh(anyString());
    verify(gateway).logout("access-1");
  }

  /** 绑定模式下请求期间本地账号被换绑：原请求终止，不沿用旧本地身份继续执行。 */
  @Test
  void requestInFlightStopsWhenBoundLocalAccountChanges() throws Exception {
    when(config.isPageControlled()).thenReturn(false);
    when(config.isExternalAccountRequired()).thenReturn(true);
    when(config.tokenKey(anyString())).thenReturn("__SSO_ONLY__");
    MockHttpSession session = new MockHttpSession();
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setSession(session);
    TokenData issued = token("access-1", "refresh-1");
    issued.setPageCode(null);
    tokens.put(session, "__SSO_ONLY__", new StoredToken(issued, System.currentTimeMillis() / 1000L));
    signIn(session, "user-1");
    session.setAttribute(LOCAL_USER_ID_ATTRIBUTE, "108");
    ActiveTokenData checked = active("user-1");
    checked.setPageCode(null);

    CountDownLatch checkStarted = new CountDownLatch(1);
    CountDownLatch allowCheckFinish = new CountDownLatch(1);
    when(gateway.checkAccessToken("access-1", page.getCode())).thenAnswer(invocation -> {
      checkStarted.countDown();
      allowCheckFinish.await(5, TimeUnit.SECONDS);
      return checked;
    });
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<PageAccessService.AccessResult> inFlight = pool.submit(() -> access.enter(request, page));
      assertTrue(checkStarted.await(5, TimeUnit.SECONDS));
      // 平台把同一个用户改绑到另一个本地账号：令牌与本地编号一起更新
      TokenData rebound = token("access-2", "refresh-2");
      rebound.setPageCode(null);
      tokens.put(session, "__SSO_ONLY__", new StoredToken(rebound, System.currentTimeMillis() / 1000L));
      session.setAttribute(LOCAL_USER_ID_ATTRIBUTE, "107");
      allowCheckFinish.countDown();

      PageAccessService.AccessResult decision = inFlight.get(5, TimeUnit.SECONDS);
      assertFalse(decision.isAllowed());
      assertEquals(URI.create("http://sso.example.test/authorize"), decision.getRedirect());
    } finally {
      pool.shutdownNow();
    }
    verify(gateway, never()).refresh(anyString());
  }

  /** 读令牌后、创建登录事务前会话被并发退出销毁：换新会话重试，不抛 500。 */
  @Test
  void sessionInvalidatedBeforeLoginTransactionFallsBackToFreshSession() {
    MockHttpSession session = new MockHttpSession() {
      @Override
      public Object getAttribute(String name) {
        if (name.startsWith(LoginStateStore.class.getName())) {
          invalidate();
          throw new IllegalStateException("session invalidated");
        }
        return super.getAttribute(name);
      }
    };
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setSession(session);
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    PageAccessService.AccessResult decision = access.enter(request, page);

    assertFalse(decision.isAllowed());
    assertEquals(URI.create("http://sso.example.test/authorize"), decision.getRedirect());
    HttpSession fresh = request.getSession(false);
    assertNotNull(fresh);
    assertNotSame(session, fresh);
    ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
    verify(gateway).authorizeUrl(state.capture(), eq(page.getCode()));
    assertNotNull(states.consume(fresh, state.getValue()));
  }

  /** 并发换账号的中间态：旧令牌即使仍被 SSO 认为有效，也不能配上新会话用户放行。 */
  @Test
  void staleTokenForAnotherUserIsRejectedAndCleared() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    MockHttpSession session = (MockHttpSession) request.getSession();
    tokens.put(session, page.getCode(), new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L));
    signIn(session, "user-2");                      // 会话已切换到 user-2，令牌仍属于 user-1
    when(gateway.checkAccessToken("old", page.getCode())).thenReturn(active("user-1"));
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    PageAccessService.AccessResult decision = access.enter(request, page);

    assertFalse(decision.isAllowed());
    assertEquals(URI.create("http://sso.example.test/authorize"), decision.getRedirect());
    assertNull(tokens.get(session, page.getCode()));
    verify(gateway, never()).refresh(anyString());
  }

  /** 与并发退出交错的请求：会话已被销毁时不能抛 500，应按未登录重新发起授权。 */
  @Test
  void enterAfterSessionInvalidatedStartsFreshAuthorization() {
    MockHttpSession session = new MockHttpSession();
    tokens.put(session, page.getCode(), new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L));
    signIn(session, "user-1");
    session.invalidate();
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setSession(session);
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    PageAccessService.AccessResult decision = access.enter(request, page);

    assertFalse(decision.isAllowed());
    assertEquals(URI.create("http://sso.example.test/authorize"), decision.getRedirect());
    verify(gateway, never()).checkAccessToken(anyString(), anyString());
  }

  @Test
  void callbackConsumesStateAndStoresOnlyServerSideToken() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    String state = states.begin(request.getSession(), page.getCode(), page.getPath());
    TokenData issued = token("access-1", "refresh-1");
    when(gateway.exchangeCode("one-time-code")).thenReturn(issued);
    when(gateway.checkAccessToken("access-1", page.getCode())).thenReturn(active("user-1"));
    UserInfo user = enabledUser("user-1");
    when(gateway.getUserInfo("access-1")).thenReturn(user);

    assertEquals(URI.create(page.getPath()), access.completeCallback(request, "one-time-code", state, null));
    assertEquals("access-1", tokens.get(request.getSession(), page.getCode()).getAccessToken());
    assertSame(user, access.currentUser(request.getSession()));
    assertThrows(ResponseStatusException.class,
        () -> access.completeCallback(request, "one-time-code", state, null));
    verify(gateway, times(1)).exchangeCode("one-time-code");
  }

  /** SSO 没有返回完整 Token 时，回调必须按协议失败，而不是抛出空指针。 */
  @Test
  void callbackWithMissingTokenReturnsBadGateway() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    String state = states.begin(request.getSession(), page.getCode(), page.getPath());
    when(gateway.exchangeCode("empty-token-code")).thenReturn(null);

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> access.completeCallback(request, "empty-token-code", state, null));

    assertEquals(HttpStatus.BAD_GATEWAY, error.getStatus());
  }

  /** 回调读取 state 时恰逢并发退出销毁会话：应按登录事务失效返回 400，而不是 500。 */
  @Test
  void callbackWhenSessionInvalidatedDuringStateConsumeReturnsBadRequest() {
    MockHttpSession invalidatedDuringRead = new MockHttpSession() {
      @Override
      public Object getAttribute(String name) {
        throw new IllegalStateException("session invalidated");
      }
    };
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setSession(invalidatedDuringRead);

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> access.completeCallback(request, "code-1", "state-1", null));

    assertEquals(HttpStatus.BAD_REQUEST, error.getStatus());
    verify(gateway, never()).exchangeCode(anyString());
  }

  /** 页面退出与首页计数遇到已被并发销毁的会话：返回 false / 0，不抛异常。 */
  @Test
  void invalidatedSessionTreatedAsLoggedOut() {
    MockHttpSession session = new MockHttpSession();
    session.invalidate();

    assertFalse(access.logoutPage(session, page.getCode()));
    assertEquals(Integer.valueOf(0), access.countValidAccessTokens(session));
    verify(gateway, never()).logout(anyString());
  }

  /** 同一 B 会话换账号后，不能同时保留上一个账号的页面 Token。 */
  @Test
  void callbackForDifferentUserClearsEarlierPageTokens() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    Page secondPage = new PageCatalog().requireByCode("B_PAGE_02");

    String firstState = states.begin(request.getSession(), page.getCode(), page.getPath());
    when(gateway.exchangeCode("code-user-1")).thenReturn(token("access-1", "refresh-1"));
    when(gateway.checkAccessToken("access-1", page.getCode())).thenReturn(active("user-1"));
    when(gateway.getUserInfo("access-1")).thenReturn(enabledUser("user-1"));
    access.completeCallback(request, "code-user-1", firstState, null);

    String secondState = states.begin(request.getSession(), secondPage.getCode(), secondPage.getPath());
    TokenData secondIssued = token("access-2", "refresh-2");
    secondIssued.setPageCode(secondPage.getCode());
    secondIssued.setOpenid("user-2");
    ActiveTokenData secondChecked = active("user-2");
    secondChecked.setPageCode(secondPage.getCode());
    UserInfo secondUser = enabledUser("user-2");
    when(gateway.exchangeCode("code-user-2")).thenReturn(secondIssued);
    when(gateway.checkAccessToken("access-2", secondPage.getCode())).thenReturn(secondChecked);
    when(gateway.getUserInfo("access-2")).thenReturn(secondUser);

    assertEquals(URI.create(secondPage.getPath()),
        access.completeCallback(request, "code-user-2", secondState, null));
    assertNull(tokens.get(request.getSession(), page.getCode()));
    assertEquals("access-2", tokens.get(request.getSession(), secondPage.getCode()).getAccessToken());
    assertSame(secondUser, access.currentUser(request.getSession()));
    verify(gateway, never()).logout(anyString());
  }

  @Test
  void gatewayUnavailableMustNotAuthorizeOrRedirectAsIfTokenExpired() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    tokens.put(request.getSession(), page.getCode(), new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L));
    when(gateway.checkAccessToken("old", page.getCode()))
        .thenThrow(new SsoClientException("SSO unavailable", true));

    ResponseStatusException error =
        assertThrows(ResponseStatusException.class, () -> access.enter(request, page));
    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
    verify(gateway, never()).authorizeUrl(anyString(), anyString());
    verify(gateway, never()).refresh(anyString());
  }

  @Test
  void ssoOnlyReusesOneTokenAndStillChecksEachPage() {
    when(config.isPageControlled()).thenReturn(false);
    when(config.tokenKey(anyString())).thenReturn("__SSO_ONLY__");
    MockHttpServletRequest request = new MockHttpServletRequest();
    TokenData shared = token("shared-access", "shared-refresh");
    shared.setPageCode(null);
    tokens.put(request.getSession(), "__SSO_ONLY__", new StoredToken(shared, System.currentTimeMillis() / 1000L));
    signIn(request.getSession(), "user-1");
    ActiveTokenData checked = active("user-1");
    checked.setPageCode(null);
    when(gateway.checkAccessToken(eq("shared-access"), anyString())).thenReturn(checked);

    Page otherPage = new PageCatalog().requireByCode("B_PAGE_02");
    assertTrue(access.enter(request, page).isAllowed());
    assertTrue(access.enter(request, otherPage).isAllowed());
    assertEquals(1, tokens.size(request.getSession()));
    verify(gateway).checkAccessToken("shared-access", "B_PAGE_01");
    verify(gateway).checkAccessToken("shared-access", "B_PAGE_02");
    verify(gateway, never()).authorizeUrl(anyString(), anyString());
  }

  @Test
  void systemLogoutSkipsEmptyEntriesAndRevokesEachTokenOnce() {
    MockHttpSession session = new MockHttpSession();
    StoredToken shared = new StoredToken(token("same-access", "same-refresh"), System.currentTimeMillis() / 1000L);
    tokens.put(session, "B_PAGE_01", shared);
    tokens.put(session, "B_PAGE_02", shared);
    tokens.put(session, "B_PAGE_03", null);
    when(gateway.logout("same-access")).thenReturn(true);

    PageAccessService.LogoutSummary summary = access.logoutSystem(session);

    assertEquals(1, summary.getAttempted());
    assertEquals(1, summary.getConfirmed());
    assertTrue(session.isInvalid());
    verify(gateway, times(1)).logout("same-access");
  }

  /** 退出必须在锁内先清空本地令牌并销毁会话，再做远端注销；否则远端调用期间仍可能用旧令牌放行。 */
  @Test
  void systemLogoutClearsLocalTokensBeforeRemoteRevocation() {
    PageTokenStore spyTokens = spy(new PageTokenStore());
    PageAccessService service = new PageAccessService(config, gateway, states, spyTokens,
        new SessionLocks(), localUserId -> "108".equals(localUserId));
    MockHttpSession session = new MockHttpSession();
    spyTokens.put(session, page.getCode(), new StoredToken(token("access-1", "refresh-1"), System.currentTimeMillis() / 1000L));
    when(gateway.logout("access-1")).thenAnswer(invocation -> {
      assertTrue(session.isInvalid());              // 远端注销开始时本地会话与令牌已经清掉
      return true;
    });

    PageAccessService.LogoutSummary summary = service.logoutSystem(session);

    assertEquals(1, summary.getAttempted());
    assertEquals(1, summary.getConfirmed());
    InOrder order = inOrder(spyTokens, gateway);
    order.verify(spyTokens).clear(session);
    order.verify(gateway).logout("access-1");
    assertTrue(session.isInvalid());
  }

  /** 刷新请求超时后，不确定远端是否已消费旧值；下一次必须重新授权。 */
  @Test
  void refreshTimeoutClearsLocalTokenAndDoesNotReplayOldRefreshToken() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    StoredToken old = new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L);
    tokens.put(request.getSession(), page.getCode(), old);
    signIn(request.getSession(), "user-1");
    when(gateway.checkAccessToken("old", page.getCode())).thenReturn(new ActiveTokenData());
    when(gateway.refresh("refresh-old")).thenThrow(new SsoClientException("refresh timeout", true));
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> access.enter(request, page));

    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
    assertNull(tokens.get(request.getSession(), page.getCode()));
    verify(gateway, never()).authorizeUrl(anyString(), anyString());

    PageAccessService.AccessResult next = access.enter(request, page);
    assertFalse(next.isAllowed());
    assertEquals(URI.create("http://sso.example.test/authorize"), next.getRedirect());
    verify(gateway, times(1)).refresh("refresh-old");
  }

  /** 已轮换成功后，新 AccessToken 校验超时也不能让旧 RefreshToken 留给下一次请求。 */
  @Test
  void newTokenCheckTimeoutClearsLocalTokenAndDoesNotReplayOldRefreshToken() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    StoredToken old = new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L);
    tokens.put(request.getSession(), page.getCode(), old);
    signIn(request.getSession(), "user-1");
    when(gateway.checkAccessToken("old", page.getCode())).thenReturn(new ActiveTokenData());
    when(gateway.refresh("refresh-old")).thenReturn(token("new", "refresh-new"));
    when(gateway.checkAccessToken("new", page.getCode()))
        .thenThrow(new SsoClientException("check timeout", true));
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> access.enter(request, page));

    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
    assertNull(tokens.get(request.getSession(), page.getCode()));
    verify(gateway, never()).authorizeUrl(anyString(), anyString());

    PageAccessService.AccessResult next = access.enter(request, page);
    assertFalse(next.isAllowed());
    assertEquals(URI.create("http://sso.example.test/authorize"), next.getRedirect());
    verify(gateway, times(1)).refresh("refresh-old");
    verify(gateway, times(1)).checkAccessToken("new", page.getCode());
  }

  /** 刷新响应绑定异常时，旧 RefreshToken 也可能已消费，下一次必须重新授权。 */
  @Test
  void malformedRefreshResponseClearsLocalTokenAndDoesNotReplayOldRefreshToken() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    StoredToken old = new StoredToken(token("old", "refresh-old"), System.currentTimeMillis() / 1000L);
    tokens.put(request.getSession(), page.getCode(), old);
    signIn(request.getSession(), "user-1");
    TokenData malformed = token("new", "refresh-new");
    malformed.setClientId("wrong-client");
    when(gateway.checkAccessToken("old", page.getCode())).thenReturn(new ActiveTokenData());
    when(gateway.refresh("refresh-old")).thenReturn(malformed);
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> access.enter(request, page));

    assertEquals(HttpStatus.BAD_GATEWAY, error.getStatus());
    assertNull(tokens.get(request.getSession(), page.getCode()));

    PageAccessService.AccessResult next = access.enter(request, page);
    assertFalse(next.isAllowed());
    assertEquals(URI.create("http://sso.example.test/authorize"), next.getRedirect());
    verify(gateway, times(1)).refresh("refresh-old");
    verify(gateway, never()).checkAccessToken("new", page.getCode());
  }

  @Test
  void logoutGlobalClearsLocalSessionAndBuildsSsoLogoutUrl() {
    MockHttpSession session = new MockHttpSession();
    tokens.put(session, page.getCode(), new StoredToken(token("access-1", "refresh-1"), 1000L));
    when(config.getCallbackUrl()).thenReturn("http://localhost:18085/api/auth/callback");
    when(gateway.logout("access-1")).thenReturn(true);
    when(gateway.globalLogoutUrl("http://localhost:18085/"))
        .thenReturn("http://localhost:19089/oauth2Server/oauth2/logout?client_id=client-b&post_logout_redirect_uri=http://localhost:18085/");

    PageAccessService.GlobalLogoutResult result = access.logoutGlobal(session);

    assertEquals(1, result.getAttempted());
    assertEquals(1, result.getConfirmed());
    assertEquals(
        "http://localhost:19089/oauth2Server/oauth2/logout?client_id=client-b&post_logout_redirect_uri=http://localhost:18085/",
        result.getLogoutUrl());
    assertTrue(session.isInvalid());
  }

  @Test
  void boundCallbackEstablishesLocalAccountAndAllowsNextPage() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    String state = prepareBoundCallback(request, "108");

    assertEquals(URI.create(page.getPath()), access.completeCallback(request, "bound-code", state, null));
    assertEquals("user-1", access.currentUser(request.getSession()).getId());
    assertEquals("108", access.currentLocalUserId(request.getSession()));
    assertTrue(access.enter(request, page).isAllowed());
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"109", "999"})
  void boundCallbackRejectsMissingOrUnavailableLocalAccount(String localUserId) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    String state = prepareBoundCallback(request, localUserId);

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> access.completeCallback(request, "bound-code", state, null));

    assertEquals(HttpStatus.FORBIDDEN, error.getStatus());
    assertNull(access.currentLocalUserId(request.getSession()));
    assertNull(access.currentUser(request.getSession()));
    assertEquals(0, tokens.size(request.getSession()));
  }

  @Test
  void invalidPlatformGrantEndsBoundLocalLoginBeforeReauthorization() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    String state = prepareBoundCallback(request, "108");
    access.completeCallback(request, "bound-code", state, null);
    when(gateway.checkAccessToken("bound-access", page.getCode())).thenReturn(new ActiveTokenData());
    when(gateway.refresh("bound-refresh")).thenThrow(new SsoClientException("授权已失效", false));
    when(gateway.authorizeUrl(anyString(), eq(page.getCode())))
        .thenReturn("http://sso.example.test/authorize");

    assertFalse(access.enter(request, page).isAllowed());
    assertNull(access.currentLocalUserId(request.getSession()));
    assertNull(access.currentUser(request.getSession()));
    assertEquals(0, tokens.size(request.getSession()));
  }

  /** 模拟无锁快路径所需的会话用户属性：真实流程由回调写入，测试里直接植入令牌时需一并设置。 */
  private void signIn(HttpSession session, String userId) {
    session.setAttribute(USER_ATTRIBUTE, enabledUser(userId));
  }

  private String prepareBoundCallback(MockHttpServletRequest request, String localUserId) {
    when(config.isPageControlled()).thenReturn(false);
    when(config.isExternalAccountRequired()).thenReturn(true);
    when(config.tokenKey(anyString())).thenReturn("__SSO_ONLY__");
    TokenData issued = token("bound-access", "bound-refresh");
    issued.setPageCode(null);
    ActiveTokenData checked = active("user-1");
    checked.setPageCode(null);
    UserInfo user = enabledUser("user-1");
    user.setExternalUserId(localUserId);
    when(gateway.exchangeCode("bound-code")).thenReturn(issued);
    when(gateway.checkAccessToken("bound-access", page.getCode())).thenReturn(checked);
    when(gateway.getUserInfo("bound-access")).thenReturn(user);
    return states.begin(request.getSession(), page.getCode(), page.getPath());
  }

  private TokenData token(String accessToken, String refreshToken) {
    TokenData token = new TokenData();
    token.setAccessToken(accessToken);
    token.setRefreshToken(refreshToken);
    token.setClientId("client-b");
    token.setPageCode(page.getCode());
    token.setOpenid("user-1");
    token.setExpiresIn(3600L);
    token.setRefreshExpiresIn(7200L);
    return token;
  }

  private ActiveTokenData active(String uid) {
    ActiveTokenData token = new ActiveTokenData();
    token.setActive(true);
    token.setClientId("client-b");
    token.setPageCode(page.getCode());
    token.setUid(uid);
    return token;
  }

  private UserInfo enabledUser(String id) {
    UserInfo user = new UserInfo();
    user.setId(id);
    user.setEnableStatus(1);
    return user;
  }
}
