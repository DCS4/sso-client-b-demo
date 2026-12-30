package com.dcs4.ssoclient.auth;

import com.dcs4.ssoclient.auth.LoginStateStore.LoginTransaction;
import com.dcs4.ssoclient.auth.PageCatalog.Page;
import com.dcs4.ssoclient.config.SsoConfig;
import com.dcs4.ssoclient.sso.SsoGateway.SsoClientException;
import com.dcs4.ssoclient.sso.SsoGateway;
import com.dcs4.ssoclient.sso.SsoModels.ActiveTokenData;
import com.dcs4.ssoclient.sso.SsoModels.StoredToken;
import com.dcs4.ssoclient.sso.SsoModels.TokenData;
import com.dcs4.ssoclient.sso.SsoModels.UserInfo;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

/** B 系统的公共授权流程：页面校验、固定回调、Token 刷新和本地退出。 */
@Service
public class PageAccessService {
  private static final Logger log = LoggerFactory.getLogger(PageAccessService.class);
  private static final String USER_ATTRIBUTE = PageAccessService.class.getName() + ".user";
  private static final String LOCAL_USER_ID_ATTRIBUTE = PageAccessService.class.getName() + ".localUserId";

  private final SsoConfig config;
  private final SsoGateway sso;
  private final LoginStateStore states;
  private final PageTokenStore tokens;
  private final SessionLocks sessionLocks;
  private final LocalAccountDirectory localAccounts;

  public PageAccessService(
      SsoConfig config, SsoGateway sso, LoginStateStore states, PageTokenStore tokens,
      SessionLocks sessionLocks, LocalAccountDirectory localAccounts) {
    this.config = config;
    this.sso = sso;
    this.states = states;
    this.tokens = tokens;
    this.sessionLocks = sessionLocks;
    this.localAccounts = localAccounts;
  }

  /** 每次真实页面请求都从后端进入；只检查前端菜单不能防止直接 URL 越权。 */
  public AccessResult enter(HttpServletRequest request, Page page) {
    // 1. 找到当前会话的 Token 键：受控模式按页保存，普通 SSO 共用一组。
    HttpSession session = request.getSession(true);
    String tokenKey = config.tokenKey(page.getCode());
    log.debug("[PageAccessService] 检查页面授权: pageCode={}, path={}",
        page.getCode(), page.getPath());
    try {
      // 0. 读取本次请求开始时的令牌、平台用户与本地账号，作为后续核对用的起点快照。
      SessionSnapshot snapshot = snapshot(session, tokenKey);
      StoredToken current = snapshot.token;
      if (current != null) {
        // 必绑模式先校验本地账号（可能查库或远程，放在锁外）。
        // 校验失败时只清理“本次检查的那个身份仍在线”的会话，避免误清请求期间刚登录的新账号。
        if (config.isExternalAccountRequired()
            && !isEnabledLocalAccount(snapshot.localUserId)) {
          if (clearIfStillCurrent(session, tokenKey, snapshot)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "本地账号未开通或已停用");
          }
          log.info("[PageAccessService] 本地账号校验失败但会话已换成其他账号，只终止旧请求: pageCode={}",
              page.getCode());
        } else {
          log.info("[PageAccessService] 发现本地缓存 Token，执行 checkAccessToken 校验: pageCode={}", page.getCode());
          // 2. 快路径：实时校验不加会话锁，同一会话的并发请求可以同时向 SSO 校验。
          //    远程校验返回后、放行前，短暂拿锁核对“令牌与身份仍是本次校验的那一份”，
          //    避免校验期间发生的页面退出、刷新或换账号被这一请求忽略。
          ActiveTokenData checked = checkOrFailClosed(current.getAccessToken(), page.getCode());
          if (matches(checked, current, page.getCode())
              && userMatchesToken(snapshot.user, current)
              && stillCurrent(session, tokenKey, current, snapshot.user, snapshot.localUserId)) {
            log.info("[PageAccessService] Token 仍然有效，允许访问: pageCode={}, user={}",
                page.getCode(), snapshot.user.getName());
            return AccessResult.allowed(snapshot.user);
          }

          log.warn("[PageAccessService] Token 已失效、页面绑定不符或会话身份已变化，尝试按会话串行处理: pageCode={}",
              page.getCode());
          // 3. 慢路径：只有需要刷新（或并发换号/退出导致身份尚未收敛）时才按会话串行，
          //    保证一次性 RefreshToken 只被消费一次，且不会把旧令牌配上新用户放行。
          StoredToken refreshed = refreshSingleFlight(
              session, tokenKey, current, page.getCode(), snapshot.user, snapshot.localUserId);
          // 刷新成功也要做同样的放行前复核：刷新释放锁之后，用户仍可能刚好退出了当前页面
          //（页面受控下平台用户身份还在，只靠用户比对发现不了），或换了账号。
          if (refreshed != null
              && stillCurrent(session, tokenKey, refreshed, snapshot.user, snapshot.localUserId)) {
            log.info("[PageAccessService] RefreshToken 刷新成功，允许访问: pageCode={}", page.getCode());
            return AccessResult.allowed(snapshot.user);
          }
        }
      }
    } catch (IllegalStateException invalidated) {
      // 【并发退出】会话在本次请求期间被另一个线程销毁：按未登录处理，重建会话后重新发起授权。
      log.info("[PageAccessService] 会话在授权检查期间被销毁，重新发起授权: pageCode={}", page.getCode());
      session = request.getSession(true);
    }

    // 4. 没有可用 Token：保存本次目标，生成授权地址让浏览器跳转。
    String state = beginLogin(request, session, page);
    String authUrl = sso.authorizeUrl(state, page.getCode());
    // 只记页面编码和时间；不要记录 state、code、授权 URL（其中包含一次性参数）。
    log.info("[SSO-Timing] 开始浏览器授权往返: pageCode={}", page.getCode());
    return AccessResult.redirect(URI.create(authUrl));
  }

  /**
   * 放行前的最后一次内存核对：远程校验期间可能发生页面退出、令牌刷新或切换账号。
   * 只做内存判断、不调用 SSO，拿锁时间极短，不影响并发校验。
   */
  private boolean stillCurrent(
      HttpSession session, String tokenKey, StoredToken validated,
      UserInfo userAtStart, String localAtStart) {
    ReentrantLock lock;
    try {
      lock = sessionLocks.getLock(session);
    } catch (IllegalStateException invalidated) {
      return false;
    }
    lock.lock();
    try {
      // 令牌必须还是刚才校验的那一份：被退出删除或被刷新/换号替换都不放行
      if (tokens.get(session, tokenKey) != validated) {
        return false;
      }
      UserInfo now = currentUser(session);
      return userMatchesToken(now, validated)
          && Objects.equals(userId(userAtStart), userId(now))
          && Objects.equals(localAtStart, currentLocalUserId(session));
    } catch (IllegalStateException invalidated) {
      return false;
    } finally {
      lock.unlock();
    }
  }

  /**
   * 读取本次请求开始时的令牌、平台用户与本地账号。
   * 这里不加锁：避免请求刚进来就排在正在刷新的会话锁后面；快照只作为请求起点的参考，
   * 真正放行前由 {@link #stillCurrent} 在锁内复核这三项是否仍是同一份，
   * 刷新路径也会在锁内核对持有人与本地账号是否发生变化。
   */
  private SessionSnapshot snapshot(HttpSession session, String tokenKey) {
    return new SessionSnapshot(
        tokens.get(session, tokenKey), currentUser(session), currentLocalUserId(session));
  }

  /**
   * 清理失败的本地账号授权前，先确认会话仍是本次检查的那个身份：
   * 检查期间用户可能已经用另一个本地账号重新登录，只拒绝旧请求，不能清掉新账号的登录。
   * 返回 true 表示已清理；false 表示身份已变化、未做任何清理。
   */
  private boolean clearIfStillCurrent(HttpSession session, String tokenKey, SessionSnapshot checked) {
    ReentrantLock lock = sessionLocks.getLock(session);
    lock.lock();
    try {
      StoredToken latestToken = tokens.get(session, tokenKey);
      UserInfo nowUser = currentUser(session);
      boolean sameIdentity = Objects.equals(userId(checked.user), userId(nowUser))
          && Objects.equals(checked.localUserId, currentLocalUserId(session))
          && latestToken != null
          && userMatchesToken(nowUser, latestToken);
      if (!sameIdentity) {
        return false;
      }
      tokens.clear(session);
      clearLocalIdentity(session);
      return true;
    } finally {
      lock.unlock();
    }
  }

  private String userId(UserInfo user) {
    return user == null ? null : user.getId();
  }

  /**
   * 保存登录事务。会话可能在“读出令牌之后、写入事务之前”被并发退出销毁，
   * 这里捕获后换一个新会话重试一次；仍失败说明会话无法建立，返回明确的 503。
   */
  private String beginLogin(HttpServletRequest request, HttpSession session, Page page) {
    try {
      return states.begin(session, page.getCode(), page.getPath());
    } catch (IllegalStateException invalidated) {
      log.info("[PageAccessService] 保存登录事务前会话已失效，换新会话重试: pageCode={}", page.getCode());
      HttpSession fresh = request.getSession(true);
      try {
        return states.begin(fresh, page.getCode(), page.getPath());
      } catch (IllegalStateException again) {
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "登录会话已失效，请重新打开页面");
      }
    }
  }

  /** 会话里当前用户必须与令牌持有人（openid）一致，避免并发切换账号时把两者拼在一起放行。 */
  private boolean userMatchesToken(UserInfo user, StoredToken token) {
    return user != null && token != null && user.getId() != null
        && user.getId().equals(token.getSubject());
  }

  /**
   * 单飞刷新：同一会话内只允许一个线程真正调用 /token 刷新。
   *
   * <p>拿到会话锁后先重读令牌：
   * 1. 令牌已被清空（退出、换用户或前一个刷新失败）→ 返回 null 重新授权；
   * 2. 令牌对象已被其他线程替换 → 先看持有人是否变了：
   *    2a. 换了账号或换了本地账号 → 这是“请求执行期间换了人”，直接返回 null 终止原请求，
   *        不清除新账号刚建立的授权；原请求若要继续，由调用方重新发起授权；
   *    2b. 同一账号已刷新成功 → 校验新令牌，通过就直接复用，不再消费一次性的 refresh_token；
   * 3. 会话当前用户与令牌持有人（openid）不一致 → 清掉旧令牌并返回 null；
   * 4. 只有确认仍需刷新时，才由当前线程在锁内调用一次 tryRefresh（含刷新与新令牌校验的 HTTP 调用）。
   *
   * <p>锁保存在会话属性里（SessionLocks），changeSessionId() 之后仍是同一把；
   * 多实例部署时这把进程内锁要换成分布式锁或共享会话存储。
   */
  private StoredToken refreshSingleFlight(
      HttpSession session, String tokenKey, StoredToken stale, String pageCode,
      UserInfo userAtStart, String localAtStart) {
    ReentrantLock lock = sessionLocks.getLock(session);
    lock.lock();
    try {
      StoredToken latest = tokens.get(session, tokenKey);
      if (latest == null) {
        // 等待期间已被退出、换用户或前一个刷新失败清空：交给调用方重新发起授权
        return null;
      }
      if (latest != stale) {
        // 引用不同说明别的线程已经整体替换过令牌：同账号刷新，还是换了人？
        if (!Objects.equals(stale.getSubject(), latest.getSubject())
            || !Objects.equals(localAtStart, currentLocalUserId(session))) {
          // 请求期间发生账号切换或换绑：终止原请求，不能把新账号的授权交给它继续执行
          return null;
        }
        ActiveTokenData checked = checkOrFailClosed(latest.getAccessToken(), pageCode);
        if (matches(checked, latest, pageCode) && userMatchesToken(currentUser(session), latest)) {
          return latest;
        }
      }
      if (!userMatchesToken(currentUser(session), latest)) {
        // 会话当前用户与令牌持有人不一致：清掉旧令牌，按未登录重新授权
        removeAuthorization(session, tokenKey);
        return null;
      }
      return tryRefresh(session, tokenKey, latest, pageCode);
    } finally {
      lock.unlock();
    }
  }

  /**
   * 消费 state、后端兑换 code、核对绑定、保存 Token，并 303 返回白名单目标。
   * 同一个 client_id 的所有页面只登记这一个 callback；不要为每个页面重复写协议代码。
   */
  public URI completeCallback(
      HttpServletRequest request, String code, String state, String protocolError) {
    long callbackStartNanos = System.nanoTime();
    HttpSession session = request.getSession(false);
    log.debug("[PageAccessService] 收到 SSO 回调: hasCode={}, hasState={}, error={}, sessionExists={}",
        StringUtils.hasText(code), StringUtils.hasText(state), protocolError, session != null);
    // 1. 先消费一次性 state，找回服务端保存的页面目标。
    //    读 state 也会访问 session：若此刻被并发退出销毁，按"登录事务失效"返回 400，不抛 500。
    LoginTransaction transaction;
    try {
      transaction = states.consume(session, state);
    } catch (IllegalStateException invalidated) {
      log.warn("[PageAccessService] 回调读取登录事务时会话已失效");
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "登录会话已失效，请从业务入口重试");
    }
    if (transaction == null) {
      log.warn("[PageAccessService] 登录事务不存在、过期或已使用; 请核对浏览器访问与回调的 Host");
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "登录事务不存在、过期或已使用");
    }
    // 2. 处理 SSO 拒绝和缺少 code 的情况，不在这里重新发起登录。
    if (StringUtils.hasText(protocolError)) {
      log.warn("[SSO-Timing] 授权拒绝: pageCode={}, error={}, browserRoundTripMs={}",
          transaction.getPageCode(), protocolError, browserRoundTripMs(transaction));
      HttpStatus status = HttpStatus.BAD_REQUEST;
      if ("access_denied".equals(protocolError)) {
        status = HttpStatus.FORBIDDEN;
      }
      throw new ResponseStatusException(status, "SSO 拒绝本次页面授权：" + protocolError);
    }
    if (!StringUtils.hasText(code)) {
      log.warn("[PageAccessService] SSO 回调缺少授权码");
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "SSO 未返回授权码");
    }

    try {
      log.debug("[PageAccessService] 正在兑换一次性授权码");
      // 3. 在后端兑换 code，核对返回的客户端、页面和用户标识。
      TokenData issued = sso.exchangeCode(code);
      validateIssuedToken(issued, transaction.getPageCode());
      log.info("[PageAccessService] 成功换取 Token: openid={}, pageCode={}, expiresIn={}",
          issued.getOpenid(), issued.getPageCode(), issued.getExpiresIn());
      log.info("[PageAccessService] 准备校验新签发的 Token: pageCode={}", transaction.getPageCode());
      // 4. 再向 SSO 校验新 Token，兑换成功不等于已经可以放行。
      ActiveTokenData checked = sso.checkAccessToken(issued.getAccessToken(), transaction.getPageCode());
      StoredToken stored = new StoredToken(issued, nowSeconds());
      if (!matches(checked, stored, transaction.getPageCode())) {
        log.error("[PageAccessService] 页面 Token checkAccessToken 校验未通过! active={}, pageCode={}",
            checked != null && checked.isActive(), checked == null ? null : checked.getPageCode());
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "页面 Token 校验未通过");
      }

      log.info("[PageAccessService] 准备获取用户信息: openid={}", issued.getOpenid());
      // 5. 获取用户资料，确认身份一致且用户启用。
      UserInfo user = sso.getUserInfo(issued.getAccessToken());
      if (user == null || !issued.getOpenid().equals(user.getId())
          || !Integer.valueOf(1).equals(user.getEnableStatus())) {
        String userName = null;
        Integer enableStatus = null;
        if (user != null) {
          userName = user.getName();
          enableStatus = user.getEnableStatus();
        }
        log.error("[PageAccessService] 用户信息无效或已被停用: user={}, enableStatus={}",
            userName, enableStatus);
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "用户信息无效或用户已停用");
      }
      log.info("[PageAccessService] 成功识别登录用户: name={}, userCode={}, companyCode={}",
          user.getName(), user.getUserCode(), user.getCompanyCode());

      // 6. 平台身份核验通过后，再按平台提供的编号确认本地账号。
      //    查本地账号可能访问数据库，放在会话锁外；失败也不清空会话里已有的其他账号身份。
      String localUserId = null;
      if (config.isExternalAccountRequired()) {
        localUserId = user.getExternalUserId();
        if (!isEnabledLocalAccount(localUserId)) {
          log.warn("[PageAccessService] 本地账号未开通或已停用: localUserId={}", localUserId);
          throw new ResponseStatusException(HttpStatus.FORBIDDEN, "本地账号未开通或已停用");
        }
      }

      // 7. 会话写入是临界区：与并发的页面校验、刷新、退出互斥。
      //    锁保存在会话属性里，changeSessionId() 之后仍是同一把锁。
      ReentrantLock lock = sessionLocks.getLock(session);
      lock.lock();
      try {
        UserInfo previousUser = currentUser(session);
        if (previousUser != null && (!user.getId().equals(previousUser.getId())
            || !Objects.equals(localUserId, currentLocalUserId(session)))) {
          tokens.clear(session);
        }

        // 更新会话标识，将平台身份、本地账号与本次授权一起保存到后端。
        // 先写用户身份再放令牌：无锁快路径即使读到刚写入的新令牌，也不会配上旧用户。
        request.changeSessionId();
        session.setAttribute(USER_ATTRIBUTE, user);
        session.setAttribute(LOCAL_USER_ID_ATTRIBUTE, localUserId);
        tokens.put(session, config.tokenKey(transaction.getPageCode()), stored);
      } finally {
        lock.unlock();
      }
      log.info("[SSO-Timing] 固定回调完成: pageCode={}, browserRoundTripMs={}, callbackProcessingMs={}",
          transaction.getPageCode(), browserRoundTripMs(transaction),
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callbackStartNanos));
      log.info("[PageAccessService] 登录流程成功完成，即将跳转目标页面: {}", transaction.getTargetPath());
      return URI.create(transaction.getTargetPath());
    } catch (SsoClientException e) {
      log.error("[PageAccessService] SSO 客户端通信异常", e);
      HttpStatus status = HttpStatus.BAD_REQUEST;
      if (e.isUnavailable()) {
        status = HttpStatus.SERVICE_UNAVAILABLE;
      }
      throw new ResponseStatusException(status, e.getMessage());
    } catch (IllegalStateException invalidated) {
      // 回调处理期间会话被并发退出销毁：不建立半成品会话，要求从业务入口重新发起登录。
      log.warn("[PageAccessService] 回调处理期间会话已失效: pageCode={}", transaction.getPageCode());
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "登录会话已失效，请从业务入口重试");
    }
  }

  public UserInfo currentUser(HttpSession session) {
    if (session == null) {
      return null;
    }
    Object value = session.getAttribute(USER_ATTRIBUTE);
    if (value instanceof UserInfo) {
      return (UserInfo) value;
    }
    return null;
  }

  public String currentLocalUserId(HttpSession session) {
    return session == null ? null : (String) session.getAttribute(LOCAL_USER_ID_ATTRIBUTE);
  }

  /** 必绑模式下，只有平台指定的本地账号存在并启用时，才能继续使用本地会话。 */
  private boolean isEnabledLocalAccount(String localUserId) {
    return StringUtils.hasText(localUserId) && localAccounts.isEnabled(localUserId);
  }

  private StoredToken removeAuthorization(HttpSession session, String tokenKey) {
    StoredToken removed = tokens.remove(session, tokenKey);
    // 绑定模式只有一组系统授权，失去这组授权也要清除绑定的本地身份。
    if (config.isExternalAccountRequired()) {
      clearLocalIdentity(session);
    }
    return removed;
  }

  private void clearLocalIdentity(HttpSession session) {
    session.removeAttribute(USER_ATTRIBUTE);
    session.removeAttribute(LOCAL_USER_ID_ATTRIBUTE);
  }

  /** 首页只校验本会话已有的 AccessToken，网关失败时返回 null 表示当前状态未知。 */
  public Integer countValidAccessTokens(HttpSession session) {
    if (session == null) {
      return 0;
    }
    int validCount = 0;
    try {
      for (StoredToken token : tokens.snapshot(session)) {
        String pageCode = token.getPageCode();
        ActiveTokenData checked = sso.checkAccessToken(token.getAccessToken(), pageCode);
        if (matches(checked, token, pageCode)) {
          validCount++;
        }
      }
    } catch (IllegalStateException invalidated) {
      // 与会话销毁交错（用户正在退出）：按 0 个有效令牌展示
      return 0;
    } catch (SsoClientException error) {
      log.warn("[PageAccessService] 首页授权状态校验未完成: {}", error.getMessage());
      return null;
    }
    return validCount;
  }

  /** 清本地该页面授权并撤销其 Token family；不影响 Portal SID。 */
  public boolean logoutPage(HttpSession session, String pageCode) {
    if (session == null) {
      return false;
    }
    // 1. 先移除本地授权，随后才能尝试远端注销；移除动作与会话锁互斥。
    StoredToken token;
    ReentrantLock lock;
    try {
      lock = sessionLocks.getLock(session);
    } catch (IllegalStateException invalidated) {
      return false;
    }
    lock.lock();
    try {
      token = removeAuthorization(session, config.tokenKey(pageCode));
    } catch (IllegalStateException invalidated) {
      // 会话已被并发退出销毁：没有可移除的本地授权
      return false;
    } finally {
      lock.unlock();
    }
    if (token == null) {
      return false;
    }
    // 2. 撤销远端 Token family；通信失败也不恢复已清理的本地 Token。
    try {
      return sso.logout(token.getAccessToken());
    } catch (SsoClientException e) {
      // 本地 Token 已清除；调用方会收到失败提示，但不能继续复用该 Token。
      HttpStatus status = HttpStatus.BAD_REQUEST;
      if (e.isUnavailable()) {
        status = HttpStatus.SERVICE_UNAVAILABLE;
      }
      throw new ResponseStatusException(status, "本地页面授权已清除，但 SSO 注销未确认");
    }
  }

  /** 逐个撤销本系统 Token family、销毁本地会话；不等同于 Portal 全局退出。 */
  public LogoutSummary logoutSystem(HttpSession session) {
    if (session == null) {
      return new LogoutSummary(0, 0);
    }

    // 1. 锁内完成“快照 + 清空令牌 + 销毁会话”：期间并发的刷新、回调写入、退出都要排队，
    //    不会在快照之后又写回一个没人撤销的新令牌，也不会在远端注销期间继续用旧令牌放行。
    List<StoredToken> values;
    ReentrantLock lock;
    try {
      lock = sessionLocks.getLock(session);
    } catch (IllegalStateException invalidated) {
      return new LogoutSummary(0, 0);
    }
    lock.lock();
    try {
      values = tokens.snapshot(session);
      tokens.clear(session);
      session.invalidate();
    } catch (IllegalStateException invalidated) {
      // 另一个并发退出已经销毁了会话
      return new LogoutSummary(0, 0);
    } finally {
      lock.unlock();
    }

    // 2. 远端注销是网络调用，不持锁；同一个 accessToken 只撤销一次。
    Set<String> accessTokens = new HashSet<String>();
    int confirmed = 0;
    for (StoredToken value : values) {
      if (value == null) {
        continue;
      }
      String accessToken = value.getAccessToken();
      if (accessTokens.contains(accessToken)) {
        continue;
      }
      accessTokens.add(accessToken);

      try {
        if (sso.logout(accessToken)) {
          confirmed++;
        }
      } catch (SsoClientException ignored) {
        // 一个 Token 注销失败，不影响其余 Token 和本地退出。
      }
    }
    return new LogoutSummary(accessTokens.size(), confirmed);
  }

  /**
   * 【全局单点退出（RP-Initiated Single Logout）】
   *
   * <p>1. 先调用 logoutSystem 逐个撤销 B 系统保存的本地 Token 并销毁本地 HttpSession；
   * 2. 从已登记的固定回调地址提取系统根地址（如 http://localhost:18085/），确保与 SSO 登记的 sysAddress 同源；
   * 3. 生成 SSO 全局登出地址（GET /logout），供浏览器顶层跳转以清除 SSO_SID Cookie 并销毁服务端全局会话。</p>
   */
  public GlobalLogoutResult logoutGlobal(HttpSession session) {
    // 1. 先清理本系统保存的全部页面 Token 并销毁本地会话。
    LogoutSummary summary = logoutSystem(session);
    // 2. 从固定回调地址推导与 SSO 登记同源的系统首页地址，作为全局退出后的回跳目标。
    String postLogoutRedirectUri = URI.create(config.getCallbackUrl()).resolve("/").toString();
    // 3. 生成不含密钥的 SSO 全局登出地址，交由前端触发浏览器整页跳转。
    String logoutUrl = sso.globalLogoutUrl(postLogoutRedirectUri);
    return new GlobalLogoutResult(summary.getAttempted(), summary.getConfirmed(), logoutUrl);
  }

  /**
   * 刷新令牌：调用方 refreshSingleFlight 必须已持有当前会话的锁。
   * 旧 RefreshToken 只能消费一次，验证新令牌后成对替换 Access/Refresh；任何失败都先清理本地令牌。
   */
  private StoredToken tryRefresh(
      HttpSession session, String tokenKey, StoredToken current, String pageCode) {
    // 1. 没有可用的 RefreshToken 时，清理该组本地 Token。
    if (!StringUtils.hasText(current.getRefreshToken()) || current.getRefreshExpiresAt() <= nowSeconds()) {
      removeAuthorization(session, tokenKey);
      return null;
    }
    try {
      // 2. 申请新 Token 对，并核对返回的绑定信息。
      TokenData refreshed = sso.refresh(current.getRefreshToken());
      validateIssuedToken(refreshed, pageCode);
      if (config.isExternalAccountRequired() && !current.getSubject().equals(refreshed.getOpenid())) {
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "SSO 刷新后用户身份不一致");
      }
      StoredToken replacement = new StoredToken(refreshed, nowSeconds());
      // 3. 校验新 AccessToken 通过后，才整体替换本地 Token 对。
      ActiveTokenData checked = sso.checkAccessToken(replacement.getAccessToken(), pageCode);
      if (!matches(checked, replacement, pageCode)) {
        removeAuthorization(session, tokenKey);
        return null;
      }
      // 新旧 AccessToken/RefreshToken 必须作为一对原子替换。
      tokens.put(session, tokenKey, replacement);
      return replacement;
    } catch (ResponseStatusException e) {
      // 4. 新 Token 的绑定异常时，旧 RefreshToken 也可能已被消费，不能留给下次重放。
      removeAuthorization(session, tokenKey);
      throw e;
    } catch (SsoClientException e) {
      // 5. 旧 RefreshToken 可能已被消费，先清理本地 Token，避免下次请求重放。
      removeAuthorization(session, tokenKey);
      if (e.isUnavailable()) {
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
      }
      return null;
    }
  }

  /**
   * 实时校验，失败关闭：SSO 不可达时直接报错，不能按"令牌失效"重新授权或放行。
   *
   * <p>并发说明：本方法在快路径上不加会话锁，同一会话的多个请求可并行校验；
   * 只有校验失败进入 {@link #refreshSingleFlight} 时才按会话串行，保证一次性 RefreshToken 不被并发重放。
   *
   * <p>【可选优化 TODO】当前每次页面请求都实时调用 checkAccessToken，撤销/停用/全局退出立即生效，
   * 代价是每个接口各调一次会放大 SSO 压力。若后续确需引入短缓存（建议 5~30 秒），必须同时满足：
   * 1. 只缓存正向结果（active=true 且 client_id、page_code、uid 全部匹配），键包含 accessToken（或 token 摘要）；
   * 2. 不缓存通信异常：SSO 不可达仍按失败关闭返回 502/503，禁止用旧的成功结果兜底放行；
   * 3. 令牌刷新、换用户、退出、本地令牌被移除时主动清除对应缓存；
   * 4. 与业务确认撤销延迟上限等于缓存 TTL，敏感写操作仍应强制实时校验；
   * 5. 多实例部署需共享缓存或在入口统一校验，避免各实例 TTL 不一致。
   * 在业务未确认可接受延迟前，默认保持这里的实时校验，不要直接加缓存。
   */
  private ActiveTokenData checkOrFailClosed(String accessToken, String pageCode) {
    try {
      return sso.checkAccessToken(accessToken, pageCode);
    } catch (SsoClientException e) {
      // 【失败关闭】SSO 不可达时返回错误；不能按 Token 已失效重新授权或直接放行业务页面。
      HttpStatus status = HttpStatus.BAD_GATEWAY;
      if (e.isUnavailable()) {
        status = HttpStatus.SERVICE_UNAVAILABLE;
      }
      throw new ResponseStatusException(status, e.getMessage());
    }
  }

  private boolean matches(ActiveTokenData checked, StoredToken token, String requestedPageCode) {
    String expectedPage = expectedPageCode(requestedPageCode);
    // 1. SSO 明确确认 Token 有效。
    if (checked == null || !checked.isActive()) {
      return false;
    }
    // 2. 返回结果属于当前客户端和请求的页面。
    if (!config.getClientId().equals(checked.getClientId())) {
      return false;
    }
    if (!Objects.equals(expectedPage, checked.getPageCode())) {
      return false;
    }
    // 3. 返回用户与本地这组 Token 的持有人一致。
    return token.getSubject().equals(checked.getUid());
  }

  private void validateIssuedToken(TokenData issued, String requestedPageCode) {
    String expectedPage = expectedPageCode(requestedPageCode);
    if (issued == null) {
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "SSO 返回的 Token 绑定不匹配");
    }

    // 1. Token 对和用户标识必须完整。
    if (!StringUtils.hasText(issued.getAccessToken())
        || !StringUtils.hasText(issued.getRefreshToken())
        || !StringUtils.hasText(issued.getOpenid())) {
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "SSO 返回的 Token 绑定不匹配");
    }

    // 2. 客户端和页面绑定必须与本次请求相符。
    if (!config.getClientId().equals(issued.getClientId())
        || !Objects.equals(expectedPage, issued.getPageCode())) {
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "SSO 返回的 Token 绑定不匹配");
    }
  }

  /** 受控模式绑定具体页面；SSO_ONLY 必须保持 page_code=null，不能把业务页面码混进协议。 */
  private String expectedPageCode(String pageCode) {
    if (config.isPageControlled()) {
      return pageCode;
    }
    return null;
  }

  /** 从生成 state 到回调完成的墙钟时间：包含浏览器跳转、Portal 登录等待及 B 回调处理。 */
  private long browserRoundTripMs(LoginTransaction transaction) {
    long startedAt = transaction.getStartedAtMillis();
    if (startedAt <= 0L) {
      return -1L;
    }
    return Math.max(0L, System.currentTimeMillis() - startedAt);
  }

  private long nowSeconds() {
    return System.currentTimeMillis() / 1000L;
  }

  /** 请求开始时在短锁内读到的会话身份快照。 */
  private static final class SessionSnapshot {
    final StoredToken token;
    final UserInfo user;
    final String localUserId;

    SessionSnapshot(StoredToken token, UserInfo user, String localUserId) {
      this.token = token;
      this.user = user;
      this.localUserId = localUserId;
    }
  }

  public static final class AccessResult {
    private final boolean allowed;
    private final URI redirect;
    private final UserInfo user;

    private AccessResult(boolean allowed, URI redirect, UserInfo user) {
      this.allowed = allowed;
      this.redirect = redirect;
      this.user = user;
    }

    public static AccessResult allowed(UserInfo user) {
      return new AccessResult(true, null, user);
    }

    public static AccessResult redirect(URI target) {
      return new AccessResult(false, target, null);
    }

    public boolean isAllowed() {
      return allowed;
    }

    public URI getRedirect() {
      return redirect;
    }

    public UserInfo getUser() {
      return user;
    }
  }

  public static final class LogoutSummary {
    private final int attempted;
    private final int confirmed;

    private LogoutSummary(int attempted, int confirmed) {
      this.attempted = attempted;
      this.confirmed = confirmed;
    }

    public int getAttempted() {
      return attempted;
    }

    public int getConfirmed() {
      return confirmed;
    }
  }

  public static final class GlobalLogoutResult {
    private final int attempted;
    private final int confirmed;
    private final String logoutUrl;

    private GlobalLogoutResult(int attempted, int confirmed, String logoutUrl) {
      this.attempted = attempted;
      this.confirmed = confirmed;
      this.logoutUrl = logoutUrl;
    }

    public int getAttempted() {
      return attempted;
    }

    public int getConfirmed() {
      return confirmed;
    }

    public String getLogoutUrl() {
      return logoutUrl;
    }
  }
}
