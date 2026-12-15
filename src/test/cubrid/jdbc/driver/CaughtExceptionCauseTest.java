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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cubrid.jdbc.jci.CUBRIDCommandType;
import cubrid.jdbc.jci.StreamSocket;
import cubrid.jdbc.jci.UConnection;
import cubrid.jdbc.jci.UErrorCode;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import org.junit.Test;

/**
 * An error the driver raises because of an exception it caught keeps that exception as its cause,
 * and an error with no exception behind it has none.
 */
public final class CaughtExceptionCauseTest {

    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    private static final int HANDSHAKE_LENGTH = 10;

    @Test
    public void aRefusedConnectionIsTheCause() throws Exception {
        int closed = closedPort();

        try {
            new CUBRIDDriver().connect(url(closed, ""), new Properties());
            fail("nothing listens on the port");
        } catch (SQLException expected) {
            assertEquals(UErrorCode.ER_CONNECTION, expected.getErrorCode());
            assertTrue(expected.getCause() instanceof ConnectException);
        }
    }

    @Test
    public void aRefusalByEveryAltHostIsTheCause() throws Exception {
        int closed = closedPort();
        int closedToo = closedPort();

        try {
            new CUBRIDDriver()
                    .connect(
                            url(closed, "?altHosts=" + LOOPBACK.getHostAddress() + ":" + closedToo),
                            new Properties());
            fail("nothing listens on either port");
        } catch (SQLException expected) {
            assertEquals(UErrorCode.ER_CONNECTION, expected.getErrorCode());
            assertTrue(expected.getCause() instanceof ConnectException);
        }
    }

    /** Nothing accepts on the broker's socket, so the connection waits in its backlog. */
    @Test(timeout = 10000)
    public void aBrokerThatNeverAnswersTimesOutWithItsCause() throws Exception {
        try (ServerSocket broker = new ServerSocket(0, 1, LOOPBACK)) {
            try {
                new CUBRIDDriver()
                        .connect(url(broker.getLocalPort(), "?connectTimeout=1"), new Properties());
                fail("the broker never answers");
            } catch (SQLException expected) {
                assertEquals(UErrorCode.ER_TIMEOUT, expected.getErrorCode());
                assertTrue(expected.getCause() instanceof SocketTimeoutException);
            }
        }
    }

    @Test(timeout = 10000)
    public void aLoginCutOffAfterTheHandshakeIsTheCause() throws Exception {
        try (ServerSocket broker = new ServerSocket(0, 1, LOOPBACK)) {
            Thread cutsOffTheLogin =
                    answerTheHandshake(
                            broker,
                            client -> {
                                client.setSoTimeout(5000);
                                client.getInputStream().read(new byte[8192]);
                                client.close();
                            });

            try {
                new CUBRIDDriver()
                        .connect(url(broker.getLocalPort(), "?connectTimeout=1"), new Properties());
                fail("the broker closed the connection instead of answering the login");
            } catch (SQLException expected) {
                assertEquals(CUBRIDJDBCErrorCode.ioexception_in_stream, expected.getErrorCode());
                assertTrue(expected.getCause() instanceof EOFException);
            }
            cutsOffTheLogin.join();
        }
    }

    @Test(timeout = 10000)
    public void aLoginWithoutAnAnswerTimesOutWithItsCause() throws Exception {
        try (ServerSocket broker = new ServerSocket(0, 1, LOOPBACK)) {
            Socket[] unanswered = new Socket[1];
            Thread keepsTheLoginWaiting =
                    answerTheHandshake(broker, client -> unanswered[0] = client);

            try {
                new CUBRIDDriver()
                        .connect(url(broker.getLocalPort(), "?connectTimeout=1"), new Properties());
                fail("the broker never answers the login");
            } catch (SQLException expected) {
                assertEquals(CUBRIDJDBCErrorCode.request_timeout, expected.getErrorCode());
                assertTrue(expected.getCause() instanceof SocketTimeoutException);
            } finally {
                keepsTheLoginWaiting.join();
                unanswered[0].close();
            }
        }
    }

    @Test
    public void aRefusedConnectionIsTheCauseOfAFailedXaPrepare() throws Exception {
        XAResource resource = xaConnectionTo(closedPort()).getXAResource();
        Xid xid = new CUBRIDXid(1, new byte[] {1}, new byte[] {1});
        // start and end do not reach the broker: prepare is the first request.
        resource.start(xid, XAResource.TMNOFLAGS);
        resource.end(xid, XAResource.TMSUCCESS);

        try {
            resource.prepare(xid);
            fail("nothing listens on the port");
        } catch (XAException expected) {
            assertEquals(XAException.XAER_RMERR, expected.errorCode);
            assertTrue(expected.getCause() instanceof SQLException);
            SQLException driverError = (SQLException) expected.getCause();
            assertEquals(UErrorCode.ER_UNKNOWN, driverError.getErrorCode());
            assertTrue(rootCauseOf(driverError) instanceof ConnectException);
        }
    }

    @Test
    public void aRefusedConnectionIsTheCauseOfAFailedXaRecover() throws Exception {
        XAResource resource = xaConnectionTo(closedPort()).getXAResource();

        try {
            resource.recover(XAResource.TMSTARTRSCAN);
            fail("nothing listens on the port");
        } catch (XAException expected) {
            assertEquals(XAException.XAER_RMERR, expected.errorCode);
            assertTrue(expected.getCause() instanceof SQLException);
            SQLException driverError = (SQLException) expected.getCause();
            assertEquals(UErrorCode.ER_UNKNOWN, driverError.getErrorCode());
            assertTrue(rootCauseOf(driverError) instanceof ConnectException);
        }
    }

    /** A recovered transaction has no connection of its own, so its commit opens one. */
    @Test
    public void aRefusedConnectionIsTheCauseOfAFailedXaCommit() throws Exception {
        XAResource resource = new CUBRIDXAResource(xaConnectionTo(closedPort()), "recovered");
        Xid xid = new CUBRIDXid(1, new byte[] {1}, new byte[] {1});
        CUBRIDXidTable.putXidInfo(
                "recovered", new CUBRIDXidInfo(xid, null, CUBRIDXidInfo.STATUS_RECOVERED));

        try {
            resource.commit(xid, false);
            fail("nothing listens on the port");
        } catch (XAException expected) {
            assertEquals(XAException.XAER_RMFAIL, expected.errorCode);
            assertTrue(expected.getCause() instanceof SQLException);
            SQLException driverError = (SQLException) expected.getCause();
            assertEquals(UErrorCode.ER_UNKNOWN, driverError.getErrorCode());
            assertTrue(rootCauseOf(driverError) instanceof ConnectException);
        }
    }

    /** The driver reads a parameter stream in the setter. */
    @Test
    public void aParameterStreamThatFailsIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedWithOneParameter(CUBRIDCommandType.CUBRID_STMT_INSERT));
        PreparedStatement insert = conn.prepareStatement("INSERT INTO t VALUES (?)");
        IOException failure = new IOException("the stream failed");

        try {
            insert.setBinaryStream(1, failingStream(failure), 10);
            fail("the stream failed");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.ioexception_in_stream, expected.getErrorCode());
            assertSame(failure, expected.getCause());
        }
    }

    /** A V13 CAS takes a LOB parameter as the stream it is read from. */
    @Test
    public void aLobParameterStreamThatFailsIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedWithOneParameter(CUBRIDCommandType.CUBRID_STMT_INSERT));
        PreparedStatement insert = conn.prepareStatement("INSERT INTO t VALUES (?)");
        IOException failure = new IOException("the stream failed");

        try {
            insert.setBlob(1, failingStream(failure));
            fail("the stream failed");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.ioexception_in_stream, expected.getErrorCode());
            assertSame(failure, expected.getCause());
        }
    }

    @Test
    public void theStackTraceOfAFailedConnectionStartsInTheDriver() throws Exception {
        int closed = closedPort();

        try {
            new CUBRIDDriver().connect(url(closed, ""), new Properties());
            fail("nothing listens on the port");
        } catch (SQLException expected) {
            String first = expected.getStackTrace()[0].getClassName();
            assertTrue(first, first.startsWith("cubrid.jdbc."));
        }
    }

    /** A pipe without a writer fails in java.io, which only the cause's stack trace shows. */
    @Test
    public void theStackTraceOfAFailedParameterStreamStartsInTheDriver() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedWithOneParameter(CUBRIDCommandType.CUBRID_STMT_INSERT));
        PreparedStatement insert = conn.prepareStatement("INSERT INTO t VALUES (?)");

        try {
            insert.setBinaryStream(1, new PipedInputStream(), 10);
            fail("the pipe has no writer");
        } catch (SQLException expected) {
            String first = expected.getStackTrace()[0].getClassName();
            assertTrue(first, first.startsWith("cubrid.jdbc."));
            assertEquals(
                    PipedInputStream.class.getName(),
                    expected.getCause().getStackTrace()[0].getClassName());
        }
    }

    /** The driver reports its own defect as a closed statement, and only the cause says which. */
    @Test
    public void aNullPointerExceptionWhileExecutingAPreparedQueryIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedWithOneParameter(CUBRIDCommandType.CUBRID_STMT_SELECT));
        PreparedStatement select = conn.prepareStatement("SELECT ?");
        select.setInt(1, 1);
        NullPointerException defect = new NullPointerException();
        socket.failNextReply(defect);

        try {
            select.executeQuery();
            fail("the driver failed while it executed the statement");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.prepared_statement_closed, expected.getErrorCode());
            assertSame(defect, expected.getCause());
        }
    }

    @Test
    public void aNullPointerExceptionWhileExecutingAPreparedUpdateIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedWithOneParameter(CUBRIDCommandType.CUBRID_STMT_INSERT));
        PreparedStatement insert = conn.prepareStatement("INSERT INTO t VALUES (?)");
        insert.setInt(1, 1);
        NullPointerException defect = new NullPointerException();
        socket.failNextReply(defect);

        try {
            insert.executeUpdate();
            fail("the driver failed while it executed the statement");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.prepared_statement_closed, expected.getErrorCode());
            assertSame(defect, expected.getCause());
        }
    }

    @Test
    public void aNullPointerExceptionWhileExecutingAPreparedStatementIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedWithOneParameter(CUBRIDCommandType.CUBRID_STMT_INSERT));
        PreparedStatement insert = conn.prepareStatement("INSERT INTO t VALUES (?)");
        insert.setInt(1, 1);
        NullPointerException defect = new NullPointerException();
        socket.failNextReply(defect);

        try {
            insert.execute();
            fail("the driver failed while it executed the statement");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.prepared_statement_closed, expected.getErrorCode());
            assertSame(defect, expected.getCause());
        }
    }

    @Test
    public void aNullPointerExceptionWhileExecutingAPreparedBatchIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedWithOneParameter(CUBRIDCommandType.CUBRID_STMT_INSERT));
        PreparedStatement insert = conn.prepareStatement("INSERT INTO t VALUES (?)");
        insert.setInt(1, 1);
        insert.addBatch();
        NullPointerException defect = new NullPointerException();
        socket.failNextReply(defect);

        try {
            insert.executeBatch();
            fail("the driver failed while it executed the statement");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.prepared_statement_closed, expected.getErrorCode());
            assertSame(defect, expected.getCause());
        }
    }

    @Test
    public void aNullPointerExceptionWhileExecutingAPreparedInsertIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedWithOneParameter(CUBRIDCommandType.CUBRID_STMT_INSERT));
        PreparedStatement insert = conn.prepareStatement("INSERT INTO t VALUES (?)");
        insert.setInt(1, 1);
        NullPointerException defect = new NullPointerException();
        socket.failNextReply(defect);

        try {
            ((CUBRIDPreparedStatement) insert).executeInsert();
            fail("the driver failed while it executed the statement");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.prepared_statement_closed, expected.getErrorCode());
            assertSame(defect, expected.getCause());
        }
    }

    @Test
    public void aNullPointerExceptionWhileExecutingAStatementIsTheCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        Statement statement = conn.createStatement();
        NullPointerException defect = new NullPointerException();
        socket.failNextReply(defect);

        try {
            statement.executeQuery("SELECT 1");
            fail("the driver failed while it executed the statement");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.statement_closed, expected.getErrorCode());
            assertSame(defect, expected.getCause());
        }
    }

    @Test
    public void executeInsertOnAClosedStatementHasNoCause() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        CUBRIDStatement closed = (CUBRIDStatement) conn.createStatement();
        closed.close();

        try {
            closed.executeInsert("INSERT INTO t VALUES (1)");
            fail("the statement is closed");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.statement_closed, expected.getErrorCode());
            assertNull(expected.getCause());
        }
    }

    @Test
    public void executeQueryOnAClosedPreparedStatementHasNoCause() throws Exception {
        PreparedStatement closed = closedPreparedStatement();

        try {
            closed.executeQuery();
            fail("the statement is closed");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.prepared_statement_closed, expected.getErrorCode());
            assertNull(expected.getCause());
        }
    }

    @Test
    public void executeUpdateOnAClosedPreparedStatementHasNoCause() throws Exception {
        PreparedStatement closed = closedPreparedStatement();

        try {
            closed.executeUpdate();
            fail("the statement is closed");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.prepared_statement_closed, expected.getErrorCode());
            assertNull(expected.getCause());
        }
    }

    @Test
    public void executeOnAClosedPreparedStatementHasNoCause() throws Exception {
        PreparedStatement closed = closedPreparedStatement();

        try {
            closed.execute();
            fail("the statement is closed");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.prepared_statement_closed, expected.getErrorCode());
            assertNull(expected.getCause());
        }
    }

    @Test
    public void executeBatchOnAClosedPreparedStatementHasNoCause() throws Exception {
        PreparedStatement closed = closedPreparedStatement();

        try {
            closed.executeBatch();
            fail("the statement is closed");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.prepared_statement_closed, expected.getErrorCode());
            assertNull(expected.getCause());
        }
    }

    @Test
    public void executeInsertOnAClosedPreparedStatementHasNoCause() throws Exception {
        CUBRIDPreparedStatement closed = closedPreparedStatement();

        try {
            closed.executeInsert();
            fail("the statement is closed");
        } catch (SQLException expected) {
            assertEquals(CUBRIDJDBCErrorCode.prepared_statement_closed, expected.getErrorCode());
            assertNull(expected.getCause());
        }
    }

    private static String url(int port, String properties) {
        return "jdbc:cubrid:"
                + LOOPBACK.getHostAddress()
                + ":"
                + port
                + ":demodb:dba::"
                + properties;
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, LOOPBACK)) {
            return socket.getLocalPort();
        }
    }

    private static CUBRIDXAConnection xaConnectionTo(int port) throws SQLException {
        CUBRIDXADataSource dataSource = new CUBRIDXADataSource();
        dataSource.setServerName(LOOPBACK.getHostAddress());
        dataSource.setPortNumber(port);
        dataSource.setDatabaseName("demodb");
        dataSource.setUser("dba");
        dataSource.setPassword("");
        return (CUBRIDXAConnection) dataSource.getXAConnection();
    }

    private static Throwable rootCauseOf(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private interface LoginFailure {
        void fail(Socket client) throws IOException;
    }

    /**
     * The broker hands the connection over in the same socket, as a broker does when it answers the
     * handshake with 0, and then fails the login request.
     */
    private static Thread answerTheHandshake(ServerSocket broker, LoginFailure loginFailure) {
        Thread thread =
                new Thread(
                        () -> {
                            try {
                                Socket client = broker.accept();
                                new DataInputStream(client.getInputStream())
                                        .readFully(new byte[HANDSHAKE_LENGTH]);
                                DataOutputStream out =
                                        new DataOutputStream(client.getOutputStream());
                                out.writeInt(0);
                                out.flush();
                                loginFailure.fail(client);
                            } catch (IOException e) {
                                throw new IllegalStateException(e);
                            }
                        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static InputStream failingStream(IOException failure) {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }
        };
    }

    private static CUBRIDPreparedStatement closedPreparedStatement() throws Exception {
        StreamSocket socket = new StreamSocket(UConnection.PROTOCOL_V13, 0);
        CUBRIDConnection conn = new CUBRIDConnection(socket, "jdbc:cubrid:stream", "dba");
        socket.replyNext(preparedWithOneParameter(CUBRIDCommandType.CUBRID_STMT_INSERT));
        PreparedStatement insert = conn.prepareStatement("INSERT INTO t VALUES (?)");
        insert.close();
        return (CUBRIDPreparedStatement) insert;
    }

    /** The PREPARE reply for a statement with one parameter: no result cache, no columns. */
    private static byte[] preparedWithOneParameter(byte statementType) {
        return ByteBuffer.allocate(14)
                .putInt(-1)
                .put(statementType)
                .putInt(1)
                .put((byte) 0)
                .putInt(0)
                .array();
    }
}
