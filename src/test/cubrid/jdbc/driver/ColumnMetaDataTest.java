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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UUType;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Types;
import java.util.Arrays;
import org.junit.Test;

public final class ColumnMetaDataTest {

    private static Object[] attribute(
            String name, int type, int scale, int precision, int autoIncrement, int onUpdate) {
        return new Object[] {
            name,
            (short) type,
            (short) scale,
            precision,
            (short) 0,
            (short) 0,
            (short) 0,
            (short) 0,
            "",
            1,
            "dba.t",
            "dba.t",
            (short) 0,
            "",
            (short) 0,
            (short) type,
            (short) -1,
            (short) autoIncrement,
            (short) onUpdate
        };
    }

    @Test
    public void getColumnsHasTheJdbcColumns() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replySchemaInfo(attribute("id", UUType.U_TYPE_INT, 0, 10, 1, 0));

        ResultSet rs = conn.getMetaData().getColumns(null, null, "t", null);

        ResultSetMetaData columns = rs.getMetaData();
        assertEquals(24, columns.getColumnCount());
        assertEquals("IS_NULLABLE", columns.getColumnName(18));
        assertEquals("SCOPE_CATALOG", columns.getColumnName(19));
        assertEquals("SCOPE_SCHEMA", columns.getColumnName(20));
        assertEquals("SCOPE_TABLE", columns.getColumnName(21));
        assertEquals("SOURCE_DATA_TYPE", columns.getColumnName(22));
        assertEquals("IS_AUTOINCREMENT", columns.getColumnName(23));
        assertEquals("IS_GENERATEDCOLUMN", columns.getColumnName(24));
        assertEquals(Types.VARCHAR, columns.getColumnType(19));
        assertEquals(Types.VARCHAR, columns.getColumnType(20));
        assertEquals(Types.VARCHAR, columns.getColumnType(21));
        assertEquals(Types.SMALLINT, columns.getColumnType(22));
        assertEquals(Types.VARCHAR, columns.getColumnType(23));
        assertEquals(Types.VARCHAR, columns.getColumnType(24));
    }

    @Test
    public void getColumnsTellsWhichColumnIsAutoIncrement() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replySchemaInfo(
                attribute("id", UUType.U_TYPE_INT, 0, 10, 1, 0),
                attribute("updated", UUType.U_TYPE_DATETIME, 3, 23, 0, 1));

        ResultSet rs = conn.getMetaData().getColumns(null, null, "t", null);

        assertTrue(rs.next());
        assertEquals("id", rs.getString("COLUMN_NAME"));
        assertNull(rs.getString("SCOPE_CATALOG"));
        assertNull(rs.getString("SCOPE_SCHEMA"));
        assertNull(rs.getString("SCOPE_TABLE"));
        assertNull(rs.getObject("SOURCE_DATA_TYPE"));
        assertEquals("YES", rs.getString("IS_AUTOINCREMENT"));
        assertEquals("NO", rs.getString("IS_GENERATEDCOLUMN"));
        assertTrue(rs.next());
        assertEquals("updated", rs.getString("COLUMN_NAME"));
        assertEquals("NO", rs.getString("IS_AUTOINCREMENT"));
        assertEquals("NO", rs.getString("IS_GENERATEDCOLUMN"));
        assertFalse(rs.next());
    }

    @Test
    public void autoIncrementIsUnknownWhenTheServerDoesNotSendIt() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V12, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        Object[] untilRemarks = Arrays.copyOf(attribute("id", UUType.U_TYPE_INT, 0, 10, 1, 0), 14);
        socket.replySchemaInfo(untilRemarks);

        ResultSet rs = conn.getMetaData().getColumns(null, null, "t", null);

        assertTrue(rs.next());
        assertEquals("id", rs.getString("COLUMN_NAME"));
        assertEquals("", rs.getString("IS_AUTOINCREMENT"));
        assertEquals("NO", rs.getString("IS_GENERATEDCOLUMN"));
        assertFalse(rs.next());
    }

    @Test
    public void autoIncrementAndGeneratedColumnAreUnknownBehindAGateway() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.actAsGateway();
        socket.replySchemaInfo(attribute("id", UUType.U_TYPE_INT, 0, 10, -1, -1));

        ResultSet rs = conn.getMetaData().getColumns(null, null, "t", null);

        assertTrue(rs.next());
        assertEquals("id", rs.getString("COLUMN_NAME"));
        assertEquals("", rs.getString("IS_AUTOINCREMENT"));
        assertEquals("", rs.getString("IS_GENERATEDCOLUMN"));
        assertFalse(rs.next());
    }

    @Test
    public void getVersionColumnsReturnsTheColumnsWithOnUpdate() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replySchemaInfo(
                attribute("id", UUType.U_TYPE_INT, 0, 10, 1, 0),
                attribute("updated", UUType.U_TYPE_DATETIME, 3, 23, 0, 1),
                attribute("epoch", UUType.U_TYPE_INT, 0, 10, 0, 1));

        ResultSet rs = conn.getMetaData().getVersionColumns(null, null, "t");

        assertTrue(rs.next());
        assertNull(rs.getObject("SCOPE"));
        assertEquals("updated", rs.getString("COLUMN_NAME"));
        assertEquals(Types.TIMESTAMP, rs.getInt("DATA_TYPE"));
        assertEquals("DATETIME", rs.getString("TYPE_NAME"));
        assertEquals(23, rs.getInt("COLUMN_SIZE"));
        assertNull(rs.getObject("BUFFER_LENGTH"));
        assertEquals(3, rs.getInt("DECIMAL_DIGITS"));
        assertEquals(DatabaseMetaData.versionColumnNotPseudo, rs.getInt("PSEUDO_COLUMN"));
        assertTrue(rs.next());
        assertEquals("epoch", rs.getString("COLUMN_NAME"));
        assertEquals(Types.INTEGER, rs.getInt("DATA_TYPE"));
        assertEquals("INTEGER", rs.getString("TYPE_NAME"));
        assertEquals(10, rs.getInt("COLUMN_SIZE"));
        assertEquals(0, rs.getInt("DECIMAL_DIGITS"));
        assertFalse(rs.next());
        assertEquals(1, socket.commits());
    }

    @Test
    public void getVersionColumnsAsksNothingOfAServerThatCannotTell() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V12, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");

        ResultSet rs = conn.getMetaData().getVersionColumns(null, null, "t");

        assertFalse(rs.next());
        assertEquals(0, socket.sent().length);
    }

    @Test
    public void getVersionColumnsAsksNothingOfAGateway() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.actAsGateway();

        ResultSet rs = conn.getMetaData().getVersionColumns(null, null, "t");

        assertFalse(rs.next());
        assertEquals(0, socket.sent().length);
    }
}
