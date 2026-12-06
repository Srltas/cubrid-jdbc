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

    private static CUBRIDConnection connection(StreamSocket socket) {
        return new CUBRIDConnection(socket, "jdbc:cubrid:test", "dba");
    }

    /** The CAS's reply to a read open: the handle, then the piece, released at its end. */
    private static byte[] readOpenReply(byte[] piece) {
        return ByteBuffer.allocate(Long.BYTES + Integer.BYTES * 2 + piece.length)
                .putLong(77L)
                .putInt(piece.length)
                .putInt(UStream.FLAG_EOF | UStream.FLAG_RELEASED)
                .put(piece)
                .array();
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
