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

package cubrid.jdbc.driver;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.SQLException;
import org.junit.Test;

/**
 * Internal BLOB/CLOB values over a socket with no server behind it: the ranges an application
 * passes, and when a CLOB has to be read to be measured.
 */
public final class InternalLobTest {

    private static final byte[] LOCATOR = "lob:1".getBytes(StandardCharsets.US_ASCII);

    /** The server's answer for a handle it no longer has, as after its transaction ended. */
    private static final int ER_STREAM_NOT_OPEN = -1218;

    /** "From byte 2 to the end", asked with the largest length, reads to the end. */
    @Test
    public void anUnboundedLengthFromTheSecondByteReadsToTheEnd() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        Blob blob = new CUBRIDBlob(connection(socket), 10, LOCATOR);
        byte[] tail = {1, 2, 3, 4, 5, 6, 7, 8, 9};
        socket.replyNext(readOpenReply(tail));

        assertArrayEquals(tail, readAll(blob.getBinaryStream(2, Long.MAX_VALUE)));
    }

    /** A range past the string is refused even when offset + len overflows an int. */
    @Test
    public void setStringRefusesARangePastTheString() throws Exception {
        Clob clob = connection(new StreamSocket(UConnection.PROTOCOL_V13, 0)).createClob();

        try {
            clob.setString(1, "abcdefghij", 1, Integer.MAX_VALUE);
            fail("a range past the string");
        } catch (SQLException e) {
            assertEquals(CUBRIDJDBCErrorCode.invalid_value, e.getErrorCode());
        }
    }

    /** A range past the caller's buffer is refused before any request goes out. */
    @Test
    public void aReadRangePastTheBufferIsRefusedBeforeAnyRequest() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        InputStream in = new CUBRIDBlob(connection(socket), 10, LOCATOR).getBinaryStream();
        int sent = socket.sent().length;

        try {
            in.read(new byte[10], 1, Integer.MAX_VALUE);
            fail("a range past the buffer");
        } catch (IndexOutOfBoundsException expected) {
            assertEquals("no request", sent, socket.sent().length);
        }
    }

    /** A single-byte charset named by an alias is measured by its bytes, with no read. */
    @Test
    public void aSingleByteCharsetAliasIsMeasuredWithoutARead() throws Exception {
        for (String alias : new String[] {"latin1", "ISO8859_1", "ANSI_X3.4-1968"}) {
            StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
            Clob clob = new CUBRIDClob(connection(socket), 10, LOCATOR, alias);
            socket.replyNext(readOpenReply("abcdefghij".getBytes(StandardCharsets.US_ASCII)));
            int sent = socket.sent().length;

            assertEquals(alias, 10, clob.length());
            assertEquals(alias + ": no read", sent, socket.sent().length);
        }
    }

    /** A server error in a read reaches the caller as that error, not as an I/O failure. */
    @Test
    public void aServerErrorInAReadKeepsItsCode() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);

        socket.refuseNextRequest(-1234, "no such locator");
        try {
            new CUBRIDBlob(conn, 10, LOCATOR).getBytes(1, 10);
            fail("a BLOB read the server refused");
        } catch (SQLException e) {
            assertEquals(-1234, e.getErrorCode());
        }

        socket.refuseNextRequest(-1234, "no such locator");
        try {
            new CUBRIDClob(conn, 10, LOCATOR, "UTF-8").getSubString(1, 5);
            fail("a CLOB read the server refused");
        } catch (SQLException e) {
            assertEquals(-1234, e.getErrorCode());
        }
    }

    /**
     * A read whose handle went with its transaction opens again at the next byte, not the first.
     */
    @Test
    public void aReadCutOffWithItsTransactionOpensAgainWhereItStopped() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        InputStream in = new CUBRIDBlob(connection(socket), 10, LOCATOR).getBinaryStream();
        socket.replyNext(readOpenReply(new byte[] {0, 1, 2, 3, 4}, 0));
        socket.thenRefuse(ER_STREAM_NOT_OPEN, "the stream is not open");
        socket.thenReply(readOpenReply(new byte[] {5, 6, 7, 8, 9}));

        assertArrayEquals(new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9}, readAll(in));
        assertTrue("opened again from byte 5", hasSent(socket, readFrom(5)));
    }

    /** Closing the connection releases the handle of a Blob stream kept between getBytes(). */
    @Test
    public void closingTheConnectionReleasesAKeptBlobStream() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = connection(socket);
        Blob blob = new CUBRIDBlob(conn, 10, LOCATOR);
        socket.replyNext(readOpenReply(new byte[] {0, 1, 2}));
        blob.getBytes(1, 3);
        // This window goes on from the last one, so its stream stays open for the next.
        socket.replyNext(readOpenReply(new byte[] {3, 4, 5, 6, 7, 8, 9}, 0));
        blob.getBytes(4, 3);
        int sent = socket.sent().length;

        conn.close();

        assertTrue("a release went out", socket.sent().length > sent);
    }

    private static CUBRIDConnection connection(StreamSocket socket) {
        return new CUBRIDConnection(socket, "jdbc:cubrid:test", "dba");
    }

    /** The CAS's reply to a read open: the handle, then the piece, released at its end. */
    private static byte[] readOpenReply(byte[] piece) {
        return readOpenReply(piece, UStream.FLAG_EOF | UStream.FLAG_RELEASED);
    }

    /** The CAS's reply to a read open: the handle, then the piece, with these flags. */
    private static byte[] readOpenReply(byte[] piece, int flags) {
        return ByteBuffer.allocate(Long.BYTES + Integer.BYTES * 2 + piece.length)
                .putLong(77L)
                .putInt(piece.length)
                .putInt(flags)
                .put(piece)
                .array();
    }

    /** The end of a read open's config: where the read starts, then the value's locator. */
    private static byte[] readFrom(long offset) {
        return ByteBuffer.allocate(Long.BYTES + LOCATOR.length)
                .putLong(offset)
                .put(LOCATOR)
                .array();
    }

    /** Whether these bytes went out in a row in the requests sent so far. */
    private static boolean hasSent(StreamSocket socket, byte[] bytes) {
        String sent = new String(socket.sent(), StandardCharsets.ISO_8859_1);
        return sent.contains(new String(bytes, StandardCharsets.ISO_8859_1));
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64];
        int got;
        while ((got = in.read(buf)) > 0) {
            out.write(buf, 0, got);
        }
        return out.toByteArray();
    }
}
