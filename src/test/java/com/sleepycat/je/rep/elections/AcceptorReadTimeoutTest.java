/*-
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.sleepycat.je.rep.elections;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.junit.Assert.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;

import com.sleepycat.je.rep.impl.TextProtocol.MessageExchange;
import com.sleepycat.je.rep.impl.node.NameIdPair;
import com.sleepycat.je.rep.net.DataChannel;
import com.sleepycat.je.rep.utilint.ServiceDispatcher.Response;
import com.sleepycat.je.rep.utilint.net.SimpleChannelFactory;
import com.sleepycat.je.rep.utilint.net.SimpleDataChannel;

import org.junit.After;
import org.junit.Test;

/** Exercise both reads of a real outbound JE election exchange. */
public class AcceptorReadTimeoutTest {
    private static final int READ_MS = 500;
    private static final int LIMIT_MS = 4000;

    private final TimebasedProposalGenerator proposals =
        new TimebasedProposalGenerator();
    private Socket peer;
    private MessageExchange exchange;
    private FutureTask<Void> task;
    private Thread worker;
    private Protocol protocol;
    private Protocol.Propose request;

    private void start(String service, int timeout, boolean custom)
        throws Exception {

        /* Shorten only the loopback socket timeout, not the election budget. */
        SimpleChannelFactory factory = new SimpleChannelFactory() {
            @Override
            public DataChannel connect(InetSocketAddress target,
                                       InetSocketAddress local,
                                       ConnectOptions options)
                throws IOException {

                DataChannel channel = super.connect(
                    target, local, options.setReadTimeout(timeout));
                if (!custom) {
                    return channel;
                }
                return new SimpleDataChannel(channel.getSocketChannel()) {};
            }
        };
        protocol = new Protocol(TimebasedProposalGenerator.getParser(), null,
                                "group", new NameIdPair("node", 1),
                                null, factory);
        request = protocol.new Propose(proposals.nextProposal());
        try (ServerSocket listener =
                 new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            listener.setSoTimeout(LIMIT_MS);
            exchange = protocol.new MessageExchange(
                (InetSocketAddress) listener.getLocalSocketAddress(),
                service, request);
            task = new FutureTask<>(exchange, null);
            worker = new Thread(task, "test-election-exchange");
            worker.setDaemon(true);
            worker.start();
            peer = listener.accept();
        }
        peer.setSoTimeout(LIMIT_MS);
        byte[] hello = ("Service:" + (char) service.length() + service)
            .getBytes(US_ASCII);
        assertArrayEquals(hello, peer.getInputStream().readNBytes(hello.length));
    }

    @After
    public void close() throws Exception {
        if (task != null) {
            task.cancel(true);
        }
        if (peer != null) {
            peer.close();
        }
        if (worker != null) {
            worker.join(LIMIT_MS);
            assertFalse("exchange thread leaked", worker.isAlive());
        }
    }

    private void acknowledge() throws IOException {
        peer.getOutputStream().write(Response.OK.ordinal());
        BufferedReader reader = new BufferedReader(
            new InputStreamReader(peer.getInputStream(), US_ASCII));
        assertEquals(request.wireFormat(), reader.readLine());
    }

    private void reply() throws Exception {
        Protocol.Reject reject = protocol.new Reject(proposals.nextProposal());
        peer.getOutputStream().write((reject.wireFormat() + "\n")
                                    .getBytes(US_ASCII));
        task.get(LIMIT_MS, MILLISECONDS);
        assertNull(exchange.exception);
        assertEquals(reject.wireFormat(),
                     exchange.getResponseMessage().wireFormat());
    }

    private void expectTimeout() throws Exception {
        task.get(LIMIT_MS, MILLISECONDS);
        assertTrue("expected read timeout, got " + exchange.exception,
                   exchange.exception instanceof SocketTimeoutException);
        assertNull(exchange.getResponseMessage());
        assertEquals("socket not closed", -1, peer.getInputStream().read());
    }

    @Test
    public void silentHandshake() throws Exception {
        start(Acceptor.SERVICE_NAME, READ_MS, false);
        expectTimeout();
    }

    @Test
    public void silentResponse() throws Exception {
        start(Acceptor.SERVICE_NAME, READ_MS, false);
        acknowledge();
        expectTimeout();
    }

    @Test
    public void timelyResponse() throws Exception {
        start(Acceptor.SERVICE_NAME, READ_MS, false);
        acknowledge();
        reply();
    }

    private void expectStillWaiting() throws Exception {
        assertThrows(TimeoutException.class,
                     () -> task.get(2 * READ_MS, MILLISECONDS));
        acknowledge();
        reply();
    }

    @Test
    public void noSocketTimeout() throws Exception {
        start(Acceptor.SERVICE_NAME, 0, false);
        expectStillWaiting();
    }

    @Test
    public void otherServiceUnchanged() throws Exception {
        start(Learner.SERVICE_NAME, READ_MS, false);
        expectStillWaiting();
    }

    @Test
    public void customTransportNotUnwrapped() throws Exception {
        start(Acceptor.SERVICE_NAME, READ_MS, true);
        expectStillWaiting();
    }

    @Test
    public void cancelDuringHandshake() throws Exception {
        start(Acceptor.SERVICE_NAME, LIMIT_MS, false);
        cancelExchange();
    }

    @Test
    public void cancelDuringResponse() throws Exception {
        start(Acceptor.SERVICE_NAME, LIMIT_MS, false);
        acknowledge();
        cancelExchange();
    }

    private void cancelExchange() throws Exception {
        assertTrue(task.cancel(true));
        worker.join(LIMIT_MS / 2);
        assertFalse("cancel did not interrupt read", worker.isAlive());
    }
}
