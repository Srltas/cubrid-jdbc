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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UUType;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

/**
 * BFILE/CFILE values and their handles keep the equals and hashCode contract: values equal to each
 * other hash alike, and a value keeps its hash after free(), so a HashSet still finds it.
 */
public final class FileLobEqualityTest {

    @Test
    public void equalHandlesHashAlike() {
        CUBRIDLobHandle a = handle(UUType.U_TYPE_BFILE, "lob:1", 10);
        CUBRIDLobHandle b = handle(UUType.U_TYPE_BFILE, "lob:1", 10);

        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, handle(UUType.U_TYPE_BFILE, "lob:2", 10));
    }

    /** The size grows while the value is written; the hash stays. */
    @Test
    public void aHandleKeepsItsHashAsItGrows() {
        CUBRIDLobHandle h = handle(UUType.U_TYPE_BFILE, "lob:1", 0);
        int before = h.hashCode();

        h.setLobSize(4096);

        assertEquals(before, h.hashCode());
    }

    @Test
    public void bfilesOfOneLocatorAreEqualAndHashAlike() throws Exception {
        CUBRIDConnection conn = connection();
        CUBRIDBfile a = new CUBRIDBfile(conn, packed(UUType.U_TYPE_BFILE, "lob:1", 10), true);
        CUBRIDBfile b = new CUBRIDBfile(conn, packed(UUType.U_TYPE_BFILE, "lob:1", 10), true);

        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
    }

    /** free() drops the handle: the value equals only itself and stays where a HashSet put it. */
    @Test
    public void aFreedBfileEqualsItselfAndStaysInItsSet() throws Exception {
        CUBRIDConnection conn = connection();
        CUBRIDBfile a = new CUBRIDBfile(conn, packed(UUType.U_TYPE_BFILE, "lob:1", 10), true);
        CUBRIDBfile b = new CUBRIDBfile(conn, packed(UUType.U_TYPE_BFILE, "lob:1", 10), true);
        Set<Blob> open = new HashSet<>();
        open.add(a);

        a.free();

        assertTrue(a.equals(a));
        assertFalse(a.equals(b));
        assertFalse(b.equals(a));
        assertTrue(open.remove(a));
    }

    @Test
    public void cfilesKeepTheContractToo() throws Exception {
        CUBRIDConnection conn = connection();
        CUBRIDCfile a =
                new CUBRIDCfile(conn, packed(UUType.U_TYPE_CFILE, "lob:1", 10), "UTF-8", true);
        CUBRIDCfile b =
                new CUBRIDCfile(conn, packed(UUType.U_TYPE_CFILE, "lob:1", 10), "UTF-8", true);
        Set<Clob> open = new HashSet<>();
        open.add(a);

        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());

        a.free();

        assertTrue(a.equals(a));
        assertFalse(a.equals(b));
        assertFalse(b.equals(a));
        assertTrue(open.remove(a));
    }

    private static CUBRIDConnection connection() throws IOException {
        return new CUBRIDConnection(
                new StreamSocket(UConnection.PROTOCOL_V13, 0), "jdbc:cubrid:test", "dba");
    }

    private static CUBRIDLobHandle handle(int type, String locator, long size) {
        return new CUBRIDLobHandle(type, packed(type, locator, size), true);
    }

    /** An external LOB handle as the server packs it: DB type, size, locator length, locator. */
    private static byte[] packed(int type, String locator, long size) {
        byte[] bytes = (locator + "\0").getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(Integer.BYTES + Long.BYTES + Integer.BYTES + bytes.length)
                .putInt(type)
                .putLong(size)
                .putInt(bytes.length)
                .put(bytes)
                .array();
    }
}
