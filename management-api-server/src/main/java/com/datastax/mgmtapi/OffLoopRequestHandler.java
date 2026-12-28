/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.EventExecutorGroup;
import io.netty.util.concurrent.NonStickyEventExecutorGroup;
import io.netty.util.concurrent.UnorderedThreadPoolEventExecutor;
import java.util.concurrent.TimeUnit;
import org.jboss.resteasy.plugins.server.netty.RequestDispatcher;
import org.jboss.resteasy.plugins.server.netty.RequestHandler;

/**
 * Runs the REST calls of one connection on an executor from {@link #newExecutor}, so that slow
 * calls do not hold up the event loops. Not sharable: every connection needs its own instance.
 */
class OffLoopRequestHandler extends RequestHandler {

  /** Same as the default of the plain HTTP server. Threads are only started when needed. */
  private static final int THREADS = 16;

  private final long idleTimeoutNanos;
  private long lastRequestEnd = System.nanoTime();

  OffLoopRequestHandler(RequestDispatcher dispatcher, long idleTimeout, TimeUnit unit) {
    super(dispatcher);
    this.idleTimeoutNanos = unit.toNanos(idleTimeout);
  }

  /**
   * Requests of one connection run in order, but on any free thread. An ordinary executor group
   * would tie each connection to one thread, where a request could wait behind another connection's
   * slow call while other threads are free.
   */
  static EventExecutorGroup newExecutor(String threadName) {
    return new NonStickyEventExecutorGroup(
        new UnorderedThreadPoolEventExecutor(THREADS, new DefaultThreadFactory(threadName)));
  }

  @Override
  public boolean isSharable() {
    return false;
  }

  @Override
  protected void channelRead0(ChannelHandlerContext ctx, Object msg) throws Exception {
    try {
      super.channelRead0(ctx, msg);
    } finally {
      lastRequestEnd = System.nanoTime();
    }
  }

  @Override
  public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
    // The event loop also reports a connection as idle while a long call runs. That event waits for
    // the call to end, and must not close the connection then. A really idle connection has had no
    // request for the whole timeout; half of it leaves room for timer differences.
    if (evt instanceof IdleStateEvent
        && System.nanoTime() - lastRequestEnd < idleTimeoutNanos / 2) {
      return;
    }
    super.userEventTriggered(ctx, evt);
  }
}
