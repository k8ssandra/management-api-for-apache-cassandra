/*
 * Copyright DataStax, Inc.
 *
 * Please see the included license file for details.
 */
package com.datastax.mgmtapi;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import com.datastax.mgmtapi.ipc.NativeTransport;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.channel.unix.DomainSocketAddress;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.jboss.resteasy.core.ResteasyDeploymentImpl;
import org.jboss.resteasy.plugins.server.netty.NettyJaxrsServer;
import org.jboss.resteasy.spi.ResteasyDeployment;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/** Checks that slow REST calls do not hold up other requests on the TLS and unix-socket servers. */
@RunWith(Parameterized.class)
public class NettySlowRequestTest {

  private static final int SLOW_CALLS = 4;
  // More than the number of request threads, so every thread would get a connection
  private static final int FAST_CALLS = 32;
  private static final int PROMPT_SECONDS = 2;
  private static final int MAX_BODY = 10 * 1024 * 1024;

  private enum Transport {
    TLS,
    UNIX_SOCKET
  }

  @Parameterized.Parameters(name = "{0}")
  public static Object[] transports() {
    return Transport.values();
  }

  @Parameterized.Parameter public Transport transport;

  private final SlowResource resource = new SlowResource();
  private final List<Client> clients = new ArrayList<>();
  private NettyJaxrsServer server;
  private EventLoopGroup serverLoop;
  private EventLoopGroup clientLoop;
  private SslContext clientSslContext;
  private SocketAddress address;

  @Before
  public void startServer() throws Exception {
    if (transport == Transport.TLS) {
      SelfSignedCertificate cert = new SelfSignedCertificate("first.example");
      clientSslContext =
          SslContextBuilder.forClient()
              .trustManager(InsecureTrustManagerFactory.INSTANCE)
              .keyManager(cert.key(), cert.cert())
              .build();
      clientLoop = new NioEventLoopGroup(1);
      server = new NettyJaxrsTLSServer(serverSslContext(cert));
      server.setHostname("127.0.0.1");
      server.setPort(0);
    } else {
      assumeTrue(NativeTransport.isNativeTransportAvailable());
      File socketFile = Files.createTempFile("slow-", ".sock").toFile();
      assertTrue(socketFile.delete());
      socketFile.deleteOnExit();
      address = new DomainSocketAddress(socketFile);
      clientLoop = NativeTransport.nativeEventLoopGroup(1);
      serverLoop = NativeTransport.nativeEventLoopGroup(2);
      server = new NettyJaxrsIPCServer(serverLoop, socketFile);
    }

    ResteasyDeployment deployment = new ResteasyDeploymentImpl();
    server.setDeployment(deployment);
    server.setRootResourcePath("");
    server.setSecurityDomain(null);
    server.start();
    deployment.getRegistry().addSingletonResource(resource);

    if (transport == Transport.TLS) {
      address = new InetSocketAddress("127.0.0.1", server.getPort());
    }
  }

  @After
  public void stopServer() {
    resource.release.countDown();
    for (Client client : clients) client.channel.close().syncUninterruptibly();
    if (server != null) server.stop();
    if (serverLoop != null) serverLoop.shutdownGracefully(0, 5, TimeUnit.SECONDS);
    if (clientLoop != null) clientLoop.shutdownGracefully(0, 5, TimeUnit.SECONDS);
  }

  @Test(timeout = 60_000)
  public void slowCallsDoNotBlockNewConnections() throws Exception {
    List<Client> slow = new ArrayList<>();
    for (int i = 0; i < SLOW_CALLS; i++) {
      Client client = connect();
      client.get("/slow");
      slow.add(client);
    }
    // Two is all that could ever start when requests ran on the two event-loop threads.
    assertTrue(resource.started.tryAcquire(2, 10, TimeUnit.SECONDS));

    // No connection may be tied to a thread that is busy with a slow call.
    for (int i = 0; i < FAST_CALLS; i++) {
      Client client = connect();
      client.get("/echo/" + i);
      assertEquals("" + i, client.text(PROMPT_SECONDS));
    }
    for (Client client : slow) assertTrue(client.responses.isEmpty());

    resource.release.countDown();
    for (Client client : slow) assertEquals("slow", client.text(10));
  }

  @Test(timeout = 60_000)
  public void pipelinedRequestsAreAnsweredInOrderOnOneConnection() throws Exception {
    Client client = connect();
    client.get("/slow");
    for (int i = 0; i < 50; i++) client.get("/echo/" + i);

    assertTrue(resource.started.tryAcquire(1, 10, TimeUnit.SECONDS));
    assertTrue(client.responses.isEmpty());
    resource.release.countDown();

    assertEquals("slow", client.text(10));
    for (int i = 0; i < 50; i++) assertEquals("" + i, client.text(10));

    // The connection is kept alive and still usable.
    client.get("/echo/again");
    assertEquals("again", client.text(10));
    assertTrue(client.channel.isActive());
  }

  @Test(timeout = 60_000)
  public void largeBodiesAreHandled() throws Exception {
    byte[] body = new byte[MAX_BODY];
    new Random(1).nextBytes(body);

    Client client = connect();
    client.post("/echo", body);
    Response response = client.response(30);
    assertEquals(200, response.status);
    assertArrayEquals(body, response.body);

    client.get("/echo/after");
    assertEquals("after", client.text(10));

    client.post("/echo", new byte[MAX_BODY + 1]);
    assertEquals(413, client.response(30).status);
  }

  @Test(timeout = 60_000)
  public void sslContextCanBeReplacedDuringSlowCall() throws Exception {
    assumeTrue(transport == Transport.TLS);
    Client before = connect();
    before.get("/slow");
    assertTrue(resource.started.tryAcquire(1, 10, TimeUnit.SECONDS));
    assertEquals("CN=first.example", before.serverName());

    ((NettyJaxrsTLSServer) server)
        .setSslContext(serverSslContext(new SelfSignedCertificate("second.example")));

    Client after = connect();
    after.get("/echo/new");
    assertEquals("new", after.text(PROMPT_SECONDS));
    assertEquals("CN=second.example", after.serverName());

    resource.release.countDown();
    assertEquals("slow", before.text(10));
  }

  @Test(timeout = 60_000)
  public void stopEndsRequestThreads() throws Exception {
    Client client = connect();
    client.get("/slow");
    assertTrue(resource.started.tryAcquire(1, 10, TimeUnit.SECONDS));
    Thread thread = resource.thread;

    server.stop();
    server = null;
    resource.release.countDown();

    thread.join(20_000);
    assertFalse(thread.isAlive());
  }

  private static SslContext serverSslContext(SelfSignedCertificate cert) throws Exception {
    return SslContextBuilder.forServer(cert.key(), cert.cert())
        .trustManager(InsecureTrustManagerFactory.INSTANCE)
        .clientAuth(ClientAuth.REQUIRE)
        .build();
  }

  private Client connect() throws Exception {
    Client client = new Client();
    clients.add(client);
    return client;
  }

  private static class Response {
    final int status;
    final byte[] body;

    Response(FullHttpResponse msg) {
      status = msg.status().code();
      body = ByteBufUtil.getBytes(msg.content());
    }
  }

  private class Client {
    final BlockingQueue<Response> responses = new LinkedBlockingQueue<>();
    final Channel channel;

    Client() throws Exception {
      channel =
          new Bootstrap()
              .group(clientLoop)
              .channel(
                  transport == Transport.TLS
                      ? NioSocketChannel.class
                      : NativeTransport.nativeDomainSocketChannelClass())
              .handler(
                  new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                      if (transport == Transport.TLS) {
                        ch.pipeline().addLast(clientSslContext.newHandler(ch.alloc()));
                      }
                      ch.pipeline().addLast(new HttpClientCodec());
                      ch.pipeline().addLast(new HttpObjectAggregator(2 * MAX_BODY));
                      ch.pipeline()
                          .addLast(
                              new SimpleChannelInboundHandler<FullHttpResponse>() {
                                @Override
                                protected void channelRead0(
                                    ChannelHandlerContext ctx, FullHttpResponse msg) {
                                  responses.add(new Response(msg));
                                }
                              });
                    }
                  })
              .connect(address)
              .sync()
              .channel();
    }

    void get(String path) {
      send(HttpMethod.GET, path, new byte[0]);
    }

    void post(String path, byte[] body) {
      send(HttpMethod.POST, path, body);
    }

    private void send(HttpMethod method, String path, byte[] body) {
      FullHttpRequest request =
          new DefaultFullHttpRequest(
              HttpVersion.HTTP_1_1, method, path, Unpooled.wrappedBuffer(body));
      request.headers().set(HttpHeaderNames.HOST, "localhost");
      request.headers().set(HttpHeaderNames.CONTENT_LENGTH, body.length);
      request.headers().set(HttpHeaderNames.CONTENT_TYPE, MediaType.APPLICATION_OCTET_STREAM);
      channel.writeAndFlush(request);
    }

    Response response(int seconds) throws InterruptedException {
      Response response = responses.poll(seconds, TimeUnit.SECONDS);
      assertNotNull("no response within " + seconds + " s", response);
      return response;
    }

    String text(int seconds) throws InterruptedException {
      Response response = response(seconds);
      assertEquals(200, response.status);
      return new String(response.body, StandardCharsets.UTF_8);
    }

    String serverName() throws Exception {
      return ((X509Certificate)
              channel
                  .pipeline()
                  .get(SslHandler.class)
                  .engine()
                  .getSession()
                  .getPeerCertificates()[0])
          .getSubjectX500Principal()
          .getName();
    }
  }

  @Path("/")
  public static class SlowResource {
    final CountDownLatch release = new CountDownLatch(1);
    final Semaphore started = new Semaphore(0);
    volatile Thread thread;

    @GET
    @Path("/slow")
    @Produces(MediaType.TEXT_PLAIN)
    public String slow() throws InterruptedException {
      thread = Thread.currentThread();
      started.release();
      release.await(30, TimeUnit.SECONDS);
      return "slow";
    }

    @GET
    @Path("/echo/{value}")
    @Produces(MediaType.TEXT_PLAIN)
    public String echo(@PathParam("value") String value) {
      return value;
    }

    @POST
    @Path("/echo")
    @Consumes(MediaType.APPLICATION_OCTET_STREAM)
    @Produces(MediaType.APPLICATION_OCTET_STREAM)
    public byte[] echo(byte[] body) {
      return body;
    }
  }
}
