package com.dcs4.ssoclient.auth;

import com.dcs4.ssoclient.sso.SsoModels.StoredToken;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.servlet.http.HttpSession;
import org.springframework.stereotype.Component;

/**
 * 把 Token 对保存在服务端 HttpSession 中；键由 SsoConfig.tokenKey() 决定。
 *
 * <p>并发说明：单个 Map 操作使用 ConcurrentHashMap 保证线程安全，不再对整段校验加锁；
 * "读懂旧令牌 → 刷新 → 写回新令牌"这一串动作由 PageAccessService 按会话加锁串行，
 * 避免一次性 refresh_token 被并发重放。示例使用单实例会话，多实例适配见接入指南。
 */
@Component
public class PageTokenStore {
  private static final String ATTRIBUTE = PageTokenStore.class.getName() + ".tokens";
  /**
   * 仅用于"首次建表"的固定锁：不能锁 HttpSession 对象（Spring Session 等实现每次请求可能
   * 返回不同的包装对象，锁会失效）；建表动作很轻，全局串行不会成为热点。
   */
  private static final Object CREATION_LOCK = new Object();

  public StoredToken get(HttpSession session, String key) {
    Map<String, StoredToken> values = findTokens(session);
    return values == null ? null : values.get(key);
  }

  /** 刷新成功后用一个新 StoredToken 整体替换旧 Token 对，禁止分别覆盖两种 Token。 */
  public void put(HttpSession session, String key, StoredToken token) {
    // 忽略空值：写空令牌没有意义，也避免并发容器不接受 null
    if (token == null) {
      return;
    }
    getOrCreateTokens(session).put(key, token);
  }

  public StoredToken remove(HttpSession session, String key) {
    Map<String, StoredToken> values = findTokens(session);
    // 不移除空 Map 属性，避免"判断为空后删除"与并发写入之间发生丢令牌的竞态
    return values == null ? null : values.remove(key);
  }

  /** 账号切换时清除 B 本地全部页面 Token；不向 SSO 发起退出请求。 */
  public void clear(HttpSession session) {
    Map<String, StoredToken> values = findTokens(session);
    if (values != null) {
      // 先清空表内容：已经持有旧表引用的无锁读者（快路径）也会立即看到空表
      values.clear();
    }
    session.removeAttribute(ATTRIBUTE);
  }

  /** 返回当前令牌快照，供退出遍历或首页计数使用，遍历期间不受并发写回影响。 */
  public List<StoredToken> snapshot(HttpSession session) {
    Map<String, StoredToken> values = findTokens(session);
    return values == null ? new ArrayList<StoredToken>() : new ArrayList<StoredToken>(values.values());
  }

  public int size(HttpSession session) {
    Map<String, StoredToken> values = findTokens(session);
    return values == null ? 0 : values.size();
  }

  @SuppressWarnings("unchecked")
  private Map<String, StoredToken> findTokens(HttpSession session) {
    // Session 返回 Object，类型转换集中放在这里。
    Object raw = session.getAttribute(ATTRIBUTE);
    if (raw instanceof Map) {
      return (Map<String, StoredToken>) raw;
    }
    return null;
  }

  /**
   * 惰性创建令牌表：用固定锁做双重检查（不锁 HttpSession 对象，原因见 CREATION_LOCK），
   * 建表完成后所有读写都走 ConcurrentHashMap，不在校验路径上阻塞。
   */
  private Map<String, StoredToken> getOrCreateTokens(HttpSession session) {
    Map<String, StoredToken> values = findTokens(session);
    if (values != null) {
      return values;
    }
    synchronized (CREATION_LOCK) {
      values = findTokens(session);
      if (values == null) {
        values = new ConcurrentHashMap<String, StoredToken>();
        session.setAttribute(ATTRIBUTE, values);
      }
      return values;
    }
  }
}
