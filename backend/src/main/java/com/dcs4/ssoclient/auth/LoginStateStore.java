package com.dcs4.ssoclient.auth;

import java.io.Serializable;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.servlet.http.HttpSession;
import org.springframework.stereotype.Component;

/**
 * 保存一次性 state 及其目标页面。同一会话用 Map 保存多个登录事务，支持多个页签。
 * 每个事务都有过期时间，回调时先删除再使用。
 *
 * <p>并发说明：事务表的读写全部在这张表对象上加短锁（begin / consume 都只是内存操作，
 * 不含网络调用，不会阻塞页面请求）；用 LinkedHashMap 记录插入顺序，超过上限时
 * 直接淘汰最早创建的事务，不需要遍历找最早到期时间。
 */
@Component
public class LoginStateStore {
  private static final String ATTRIBUTE = LoginStateStore.class.getName() + ".transactions";
  private static final long TTL_MILLIS = 10L * 60L * 1000L;
  private static final int MAX_PENDING = 16;
  /**
   * 仅用于"首次建表"的固定锁：不锁 HttpSession 对象（Spring Session 等实现可能每次请求返回
   * 不同包装对象，锁会失效）；建表动作只做一次，全局串行不构成热点。
   */
  private static final Object CREATION_LOCK = new Object();
  private final SecureRandom random = new SecureRandom();

  /** 进入未授权页面时创建 state，绑定当前服务端已登记的目标页；多个标签页可以并发授权。 */
  public String begin(HttpSession session, String pageCode, String targetPath) {
    Map<String, LoginTransaction> values = getOrCreateTransactions(session);
    synchronized (values) {
      // 1. 先清理过期记录。
      removeExpired(values);
      // 2. 超过上限时淘汰最早创建的事务（LinkedHashMap 按插入顺序迭代）。
      while (values.size() >= MAX_PENDING) {
        Iterator<String> oldest = values.keySet().iterator();
        if (!oldest.hasNext()) {
          break;
        }
        oldest.next();
        oldest.remove();
      }
      // 3. 生成随机 state，保存目标页面、开始时间和过期时间。
      String state = randomState();
      long startedAtMillis = System.currentTimeMillis();
      long expiresAt = startedAtMillis + TTL_MILLIS;
      values.put(state, new LoginTransaction(pageCode, targetPath, startedAtMillis, expiresAt));
      return state;
    }
  }

  /** 先删除后返回；即使后续 code 兑换失败，该 state 也不能再次使用。 */
  public LoginTransaction consume(HttpSession session, String state) {
    if (session == null || state == null) {
      return null;
    }
    // 只读取已有事务，不为无效回调新建事务表。
    Map<String, LoginTransaction> values = findTransactions(session);
    if (values == null) {
      return null;
    }
    synchronized (values) {
      removeExpired(values);
      return values.remove(state);
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, LoginTransaction> findTransactions(HttpSession session) {
    Object raw = session.getAttribute(ATTRIBUTE);
    if (raw instanceof Map) {
      return (Map<String, LoginTransaction>) raw;
    }
    return null;
  }

  /** 惰性创建事务表；用固定锁做双重检查（不锁 HttpSession 对象，原因见 CREATION_LOCK）。 */
  private Map<String, LoginTransaction> getOrCreateTransactions(HttpSession session) {
    Map<String, LoginTransaction> values = findTransactions(session);
    if (values != null) {
      return values;
    }
    synchronized (CREATION_LOCK) {
      values = findTransactions(session);
      if (values == null) {
        values = new LinkedHashMap<String, LoginTransaction>();
        session.setAttribute(ATTRIBUTE, values);
      }
      return values;
    }
  }

  /** 调用方必须已经持有 values 的锁。 */
  private void removeExpired(Map<String, LoginTransaction> values) {
    long now = System.currentTimeMillis();
    Iterator<Map.Entry<String, LoginTransaction>> iterator = values.entrySet().iterator();
    while (iterator.hasNext()) {
      if (iterator.next().getValue().getExpiresAt() <= now) {
        iterator.remove();
      }
    }
  }

  private String randomState() {
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  public static final class LoginTransaction implements Serializable {
    private static final long serialVersionUID = 1L;
    private final String pageCode;
    private final String targetPath;
    // 只用于跨浏览器跳转的粗粒度耗时观测，不参与 state 过期或消费判断。
    private final long startedAtMillis;
    private final long expiresAt;

    private LoginTransaction(
        String pageCode, String targetPath, long startedAtMillis, long expiresAt) {
      this.pageCode = pageCode;
      this.targetPath = targetPath;
      this.startedAtMillis = startedAtMillis;
      this.expiresAt = expiresAt;
    }

    public String getPageCode() {
      return pageCode;
    }

    public String getTargetPath() {
      return targetPath;
    }

    public long getStartedAtMillis() {
      return startedAtMillis;
    }

    public long getExpiresAt() {
      return expiresAt;
    }
  }
}
