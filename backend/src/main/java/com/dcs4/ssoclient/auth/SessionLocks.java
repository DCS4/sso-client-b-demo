package com.dcs4.ssoclient.auth;

import java.util.concurrent.locks.ReentrantLock;
import javax.servlet.http.HttpSession;
import org.springframework.stereotype.Component;

/**
 * 每个会话一把互斥锁：只用于“刷新令牌、写入令牌与身份、退出清理”这类临界区，
 * 不包住每次页面请求的 checkAccessToken 网络调用。
 *
 * <p>为什么把锁存成会话属性，而不是按 sessionId 分段或 synchronized(session)：
 * 1. 回调成功时会执行 changeSessionId()，会话编号变了，按编号取锁会取到另一把锁，
 *    两个线程就可能同时拿同一个 refresh_token 去刷新（一次性令牌被重放，令牌族会被撤销）；
 * 2. 锁跟着会话对象走，编号怎么变都是同一把；会话销毁后锁随属性一起回收；
 * 3. 换 Spring Session 等实现时每次请求可能是不同的包装对象，synchronized(session) 会失效，
 *    而锁存在会话属性里，每个请求读到的仍是同一个锁对象。
 *
 * <p>适用前提：单实例、内存 HttpSession。多实例部署要换成分布式锁；启用会话持久化或
 * 序列化共享时，锁对象不应参与序列化（见接入指南的部署章节）。
 */
@Component
public class SessionLocks {
  private static final String LOCK_ATTRIBUTE = SessionLocks.class.getName() + ".lock";
  /** 仅用于首次创建锁对象：不锁 HttpSession，建锁动作很轻，全局串行不会成为热点。 */
  private static final Object CREATION_LOCK = new Object();

  /**
   * 返回当前会话的锁；调用方必须按 lock()/unlock() 配对使用。
   * 会话已销毁时访问属性会抛 IllegalStateException，由调用方按“未登录 / 退出中”处理。
   */
  public ReentrantLock getLock(HttpSession session) {
    Object existing = session.getAttribute(LOCK_ATTRIBUTE);
    if (existing instanceof ReentrantLock) {
      return (ReentrantLock) existing;
    }
    synchronized (CREATION_LOCK) {
      existing = session.getAttribute(LOCK_ATTRIBUTE);
      if (existing instanceof ReentrantLock) {
        return (ReentrantLock) existing;
      }
      ReentrantLock lock = new ReentrantLock();
      session.setAttribute(LOCK_ATTRIBUTE, lock);
      return lock;
    }
  }
}
