/*
 * Copyright (c) 2016 CUBRID Corporation.
 *
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 *
 * - Redistributions of source code must retain the above copyright notice,
 *   this list of conditions and the following disclaimer.
 *
 * - Redistributions in binary form must reproduce the above copyright notice,
 *   this list of conditions and the following disclaimer in the documentation
 *   and/or other materials provided with the distribution.
 *
 * - Neither the name of the <ORGANIZATION> nor the names of its contributors
 *   may be used to endorse or promote products derived from this software without
 *   specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT,
 * INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING,
 * BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA,
 * OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY,
 * WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY
 * OF SUCH DAMAGE.
 *
 */

package cubrid.jdbc.jci;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Vector;

/**
 * A connected socket with no server behind it, like {@code LegTransactionEndNotifyTest}'s: the CAS
 * protocol version and the CAS info of the last reply are what the test sets, requests are kept,
 * and the replies the requests read are the ones a test queues: a refusal or a body for each.
 */
public final class StreamSocket extends UConnection {

    private final ByteArrayOutputStream sent = new ByteArrayOutputStream();

    /** The replies the coming requests read, in order. */
    private final ByteArrayOutputStream replies = new ByteArrayOutputStream();

    private int commits;

    private int rollbacks;

    private boolean autoCommit = true;

    private int protocolOnConnect;

    private IOException connectFailure;

    private int connects;

    /**
     * @param protocolVersion the protocol version the CAS reported at connect
     * @param additionalFlags the additional-flag byte of the CAS's last reply
     */
    public StreamSocket(final int protocolVersion, final int additionalFlags) throws IOException {
        this.protocolVersion = protocolVersion;
        errorHandler = new UError(this);
        brokerInfo = new byte[BROKER_INFO_SIZE];
        brokerInfo[BROKER_INFO_DBMS_TYPE] = DBMS_CUBRID;
        brokerInfo[BROKER_INFO_FUNCTION_FLAG] = CAS_RENEWED_ERROR_CODE;
        output = new DataOutputStream(sent);
        outBuffer = new UOutputBuffer(this);
        deferred_close_handle = new Vector<Integer>();
        report(additionalFlags);
    }

    /**
     * A connection made lazily (useLazyConnection, a DataSource, XA): no handshake yet, so the
     * broker's protocol stays unknown (0) until the first request connects.
     */
    public static StreamSocket lazy(final int brokerProtocol) throws IOException {
        StreamSocket socket = new StreamSocket(0, 0);
        socket.protocolOnConnect = brokerProtocol;
        return socket;
    }

    /** The lazy connect fails with this. */
    public void failConnect(final IOException failure) {
        connectFailure = failure;
    }

    /** How many times a lazy connection has connected. */
    public int connects() {
        return connects;
    }

    /** The CAS info of the last reply: a transaction is open, with these additional flags. */
    public void report(final int additionalFlags) {
        casInfo = new byte[] {CAS_INFO_STATUS_ACTIVE, 0, 0, (byte) additionalFlags};
    }

    /** The CAS info of the last reply: no transaction is open, with these additional flags. */
    public void reportOutOfTransaction(final int additionalFlags) {
        casInfo = new byte[] {CAS_INFO_STATUS_INACTIVE, 0, 0, (byte) additionalFlags};
    }

    /** The CAS answers the next request with this server error, and the same CAS info. */
    public void refuseNextRequest(final int serverError, final String message) {
        queue(refusal(serverError, message), false);
    }

    /** After the replies queued so far, the CAS answers one more request with this server error. */
    public void thenRefuse(final int serverError, final String message) {
        queue(refusal(serverError, message), true);
    }

    /**
     * The CAS answers the next request with result code 0, this body after it, and the same CAS
     * info.
     */
    public void replyNext(final byte[] body) {
        replyNext(0, body);
    }

    /** The CAS answers the next request with this result code and this body after it. */
    public void replyNext(final int resultCode, final byte[] body) {
        queue(reply(resultCode, body), false);
    }

    /** After the replies queued so far, the CAS answers one more request with this body. */
    public void thenReply(final byte[] body) {
        queue(reply(0, body), true);
    }

    /**
     * As {@link #replyNext(byte[])}, the reply reporting a transaction open or not with these
     * additional flags; the last reply's CAS info stays until the request reads it.
     */
    public void replyNext(final byte[] body, final boolean active, final int additionalFlags) {
        byte[] last = casInfo;
        if (active) {
            report(additionalFlags);
        } else {
            reportOutOfTransaction(additionalFlags);
        }
        replyNext(body);
        casInfo = last;
    }

    /** The CAS is gone: the next request reads end of stream where its reply should be. */
    public void loseCas() {
        queue(new byte[0], false);
    }

    private byte[] refusal(final int serverError, final String message) {
        byte[] text = message.getBytes(StandardCharsets.US_ASCII);
        ByteBuffer reply = ByteBuffer.allocate(8 + 8 + text.length + 1);
        reply.putInt(8 + text.length + 1).put(casInfo);
        reply.putInt(UErrorCode.DBMS_ERROR_INDICATOR).putInt(serverError).put(text).put((byte) 0);
        return reply.array();
    }

    private byte[] reply(final int resultCode, final byte[] body) {
        ByteBuffer reply = ByteBuffer.allocate(8 + 4 + body.length);
        reply.putInt(4 + body.length).put(casInfo).putInt(resultCode).put(body);
        return reply.array();
    }

    /**
     * Puts a reply where the requests read it, after the replies queued so far or in their place.
     * Queue every reply before the requests that read them.
     */
    private void queue(final byte[] reply, final boolean afterQueued) {
        if (!afterQueued) {
            replies.reset();
        }
        replies.write(reply, 0, reply.length);
        input =
                new UTimedDataInputStream(
                        new ByteArrayInputStream(replies.toByteArray()), "cas", 0);
    }

    /** Whether the next request reconnects first. */
    public boolean reconnects() {
        return needReconnection;
    }

    /** Every request sent so far, as it went on the wire. */
    public byte[] sent() {
        return sent.toByteArray();
    }

    public int commits() {
        return commits;
    }

    public int rollbacks() {
        return rollbacks;
    }

    /** The handshake of a lazy connection, which tells the broker's protocol. */
    @Override
    protected void checkReconnect() throws IOException {
        if (connectFailure != null) {
            throw connectFailure;
        }
        if (protocolOnConnect != 0) {
            protocolVersion = protocolOnConnect;
            protocolOnConnect = 0;
            connects++;
        }
    }

    /** The broker reports the CAS alive. */
    @Override
    public boolean isValid(final int timeout) {
        return true;
    }

    @Override
    public int getPrepStmtCacheSize() {
        return 0;
    }

    public void endTransaction(final boolean commit) {
        if (commit) {
            commits++;
        } else {
            rollbacks++;
        }
    }

    protected void closeInternal() {}

    public void setAutoCommit(final boolean autoCommit) {
        this.autoCommit = autoCommit;
    }

    public boolean getAutoCommit() {
        return autoCommit;
    }
}
