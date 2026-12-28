/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.timeout.IdleStateEvent;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class OffLoopRequestHandlerTest {

  @Test
  public void idleEventRaisedDuringLongCallDoesNotCloseConnection() throws Exception {
    EmbeddedChannel channel =
        new EmbeddedChannel(new OffLoopRequestHandler(null, 2, TimeUnit.SECONDS));
    Thread.sleep(1100);

    // The event was waiting for the request to end, so it arrives right after it.
    channel.writeInbound("request");
    channel.pipeline().fireUserEventTriggered(IdleStateEvent.FIRST_ALL_IDLE_STATE_EVENT);
    assertTrue(channel.isOpen());

    Thread.sleep(1100);
    channel.pipeline().fireUserEventTriggered(IdleStateEvent.ALL_IDLE_STATE_EVENT);
    assertFalse(channel.isOpen());
  }
}
