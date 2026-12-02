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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UErrorCode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.SQLException;
import org.junit.Test;

/**
 * A lazy connection (useLazyConnection, a DataSource, XA) has not met its broker when the
 * application first asks for a LOB, so the LOB kind cannot be picked from the broker's protocol
 * yet: the connection connects first.
 */
public final class LazyConnectionLobTest {

    @Test
    public void createBlobAndCreateClobConnectFirst() throws Exception {
        StreamSocket socket = StreamSocket.lazy(UConnection.PROTOCOL_V13);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:lazy", "dba");

        assertTrue("an internal BLOB, not a BFILE", conn.createBlob() instanceof CUBRIDBlob);
        assertTrue("an internal CLOB, not a CFILE", conn.createClob() instanceof CUBRIDClob);
        assertEquals("connected once, by the first call", 1, socket.connects());
    }

    @Test
    public void createBfileConnectsBeforeItChecksTheBroker() throws Exception {
        StreamSocket socket = StreamSocket.lazy(UConnection.PROTOCOL_V13);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:lazy", "dba");
        socket.replyNext(newLobHandle().length, newLobHandle());

        Blob bfile = conn.createBfile();

        assertTrue(bfile instanceof CUBRIDBfile);
        assertTrue(((CUBRIDBfile) bfile).isFromInternalLobBroker());
    }

    /** An older broker still gets its own BLOB, the external one, and no BFILE. */
    @Test
    public void anOlderBrokerKeepsItsExternalLob() throws Exception {
        StreamSocket socket = StreamSocket.lazy(UConnection.PROTOCOL_V12);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:lazy", "dba");
        socket.replyNext(newLobHandle().length, newLobHandle());

        Blob blob = conn.createBlob();
        assertTrue(blob instanceof CUBRIDBfile);
        assertFalse(((CUBRIDBfile) blob).isFromInternalLobBroker());

        try {
            conn.createBfile();
            fail("a BFILE on a broker without internal LOBs");
        } catch (SQLException e) {
            assertEquals(UErrorCode.CAS_ER_VERSION, e.getErrorCode());
        }
    }

    /** A connect that fails says so, instead of passing the broker off as an older one. */
    @Test
    public void aFailedConnectIsReported() throws Exception {
        StreamSocket socket = StreamSocket.lazy(UConnection.PROTOCOL_V13);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:lazy", "dba");
        socket.failConnect(new IOException("the broker is not there"));

        try {
            conn.createBlob();
            fail("a LOB without a broker");
        } catch (SQLException e) {
            assertEquals(UErrorCode.ER_COMMUNICATION, e.getErrorCode());
        }
        try {
            conn.createBfile();
            fail("a BFILE without a broker");
        } catch (SQLException e) {
            assertEquals(UErrorCode.ER_COMMUNICATION, e.getErrorCode());
        }
    }

    /** The external LOB handle a NEW_LOB reply carries: type, size, locator length, locator. */
    private static byte[] newLobHandle() {
        byte[] locator = "lob:1\0".getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(Integer.BYTES + Long.BYTES + Integer.BYTES + locator.length)
                .putInt(35)
                .putLong(0)
                .putInt(locator.length)
                .put(locator)
                .array();
    }
}
