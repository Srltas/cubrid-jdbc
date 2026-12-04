/*
 * Copyright (C) 2008 Search Solution Corporation.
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

import cubrid.jdbc.jci.UGetTypeConvertedValue;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.SQLException;
import java.util.Arrays;

/**
 * A BLOB value: an internal LOB. An external LOB (BFILE) is {@link CUBRIDBfile}.
 *
 * <p>Read from a column it is a reference (the byte length and the locator naming it) whose bytes
 * are pulled from the server on demand; a scalar function result carries its content inline. Made
 * by {@link CUBRIDConnection#createBlob()} it is written front to back and held (past one chunk in
 * a temporary file) until it is freed; each binding uploads it anew.
 */
public class CUBRIDBlob implements Blob {
    private CUBRIDConnection conn;

    private byte[] internalLocator;
    private byte[] internalContent;
    private long internalLength;
    private CUBRIDInternalLobUpload upload;

    // Lets a getBytes() call that starts where the previous one ended read on instead of starting
    // over: the stream kept open, the position it has reached, and where the previous call ended.
    private InputStream seqStream;
    private long seqPos;
    private long lastEnd;

    /** An empty value to write, as {@link CUBRIDConnection#createBlob()} makes it. */
    public CUBRIDBlob(CUBRIDConnection conn) throws SQLException {
        if (conn == null) {
            throw new CUBRIDException(CUBRIDJDBCErrorCode.invalid_value);
        }

        this.conn = conn;
        this.upload = new CUBRIDInternalLobUpload(conn, true, true);
    }

    /** A value read from a result set, whose column carried a locator, not the content. */
    public CUBRIDBlob(CUBRIDConnection conn, long byteLength, byte[] locator) throws SQLException {
        if (conn == null || locator == null || byteLength < 0) {
            throw new CUBRIDException(CUBRIDJDBCErrorCode.invalid_value);
        }

        this.conn = conn;
        this.internalLocator = locator;
        this.internalLength = byteLength;
    }

    /**
     * A value with no storage behind it: a scalar function result, or other data read as a Blob.
     */
    public CUBRIDBlob(CUBRIDConnection conn, byte[] content) throws SQLException {
        if (conn == null || content == null) {
            throw new CUBRIDException(CUBRIDJDBCErrorCode.invalid_value);
        }

        this.conn = conn;
        this.internalContent = content;
        this.internalLength = content.length;
    }

    CUBRIDInternalLobUpload getUpload() {
        return upload;
    }

    @Override
    public long length() throws SQLException {
        checkFreed();
        if (upload != null) {
            return upload.length();
        }
        return internalLength;
    }

    /**
     * The server cursor is forward-only, so a window away from the last one costs a skip to it;
     * windows read in order go on with one stream instead of starting over each time.
     */
    @Override
    public synchronized byte[] getBytes(long pos, int length) throws SQLException {
        checkFreed();
        if (pos < 1 || length < 0) {
            throw conn.createCUBRIDException(CUBRIDJDBCErrorCode.invalid_value, null);
        }
        long remaining = length() - (pos - 1);
        if (length == 0 || remaining <= 0) {
            return new byte[0];
        }
        length = (int) Math.min(length, remaining);

        if (internalContent != null) {
            InputStream in = getBinaryStream(pos, length);
            try {
                return readBytes(in, length);
            } finally {
                closeQuietly(in);
            }
        }

        if (seqStream != null && pos == seqPos && conn.touchSeqReader(seqStream)) {
            try {
                return readOn(length);
            } catch (SQLException e) {
                // The cursor is gone with its transaction; start over below.
                closeSeqStream();
            }
        } else {
            closeSeqStream();
        }

        if (pos != lastEnd) {
            // A lone window keeps no cursor open.
            InputStream in = getBinaryStream(pos, length);
            try {
                byte[] b = readBytes(in, length);
                lastEnd = pos + b.length;
                return b;
            } finally {
                closeQuietly(in);
            }
        }
        seqStream = getBinaryStream(pos, remaining);
        seqPos = pos;
        // The connection keeps a few such streams and closes the least recently used.
        conn.keepSeqReader(seqStream);
        return readOn(length);
    }

    private byte[] readOn(int length) throws SQLException {
        byte[] b;
        try {
            b = readBytes(seqStream, length);
        } catch (SQLException e) {
            closeSeqStream();
            throw e;
        }
        seqPos += b.length;
        lastEnd = seqPos;
        if (b.length < length || seqPos > internalLength) {
            closeSeqStream();
        }
        return b;
    }

    private byte[] readBytes(InputStream in, int length) throws SQLException {
        byte[] buf = new byte[length];
        int total = 0;
        try {
            while (total < length) {
                int got = in.read(buf, total, length - total);
                if (got <= 0) {
                    break;
                }
                total += got;
            }
        } catch (IOException e) {
            throw conn.lobStreamFailure(e);
        }

        return total < buf.length ? Arrays.copyOf(buf, total) : buf;
    }

    private void closeSeqStream() {
        if (seqStream != null) {
            conn.dropSeqReader(seqStream);
            closeQuietly(seqStream);
            seqStream = null;
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException e) {
            // The read already produced its result; a failed close adds nothing the caller can
            // act on.
        }
    }

    @Override
    public InputStream getBinaryStream() throws SQLException {
        return getBinaryStream(1, length());
    }

    @Override
    public InputStream getBinaryStream(long pos, long length) throws SQLException {
        checkFreed();
        if (pos < 1 || length < 0) {
            throw conn.createCUBRIDException(CUBRIDJDBCErrorCode.invalid_value, null);
        }
        if (upload != null) {
            // An upload is write-only; its bytes are read back once stored.
            throw CUBRIDException.notSupported();
        }

        if (internalContent != null) {
            int from = (int) Math.min(pos - 1, internalContent.length);
            int span = (int) Math.min(length, internalContent.length - from);
            return new ByteArrayInputStream(internalContent, from, span);
        }

        return new CUBRIDInternalLobInputStream(
                conn, internalLocator, internalLength, pos - 1, length);
    }

    @Override
    public long position(byte[] pattern, long start) throws SQLException {
        throw CUBRIDException.notSupported();
    }

    @Override
    public long position(Blob pattern, long start) throws SQLException {
        throw CUBRIDException.notSupported();
    }

    @Override
    public int setBytes(long pos, byte[] bytes) throws SQLException {
        return setBytes(pos, bytes, 0, bytes.length);
    }

    /** Only appends: the bytes before pos are already written out. */
    @Override
    public int setBytes(long pos, byte[] bytes, int offset, int len) throws SQLException {
        checkWritable(pos);
        if (offset < 0 || len < 0) {
            throw conn.createCUBRIDException(CUBRIDJDBCErrorCode.invalid_value, null);
        }
        if (len > bytes.length - offset) {
            throw new IndexOutOfBoundsException();
        }

        upload.write(bytes, offset, len);
        return len;
    }

    /** Closing the stream finishes the value. */
    @Override
    public OutputStream setBinaryStream(long pos) throws SQLException {
        checkWritable(pos);
        return upload.outputStream();
    }

    @Override
    public void truncate(long len) throws SQLException {
        throw CUBRIDException.notSupported();
    }

    @Override
    public synchronized void free() throws SQLException {
        if (upload != null) {
            upload.abort();
        }
        closeSeqStream();
        conn = null;
        upload = null;
        internalLocator = null;
        internalContent = null;
    }

    private void checkFreed() throws SQLException {
        if (conn == null) {
            throw new CUBRIDException(CUBRIDJDBCErrorCode.invalid_value);
        }
    }

    private void checkWritable(long pos) throws SQLException {
        checkFreed();
        if (upload == null || upload.isFinished()) {
            throw conn.createCUBRIDException(CUBRIDJDBCErrorCode.lob_is_not_writable, null);
        }
        if (pos != upload.length() + 1) {
            throw conn.createCUBRIDException(CUBRIDJDBCErrorCode.lob_pos_invalid, null);
        }
    }

    /** Like csql: a stored value shows its locator, one with no storage its content in hex. */
    @Override
    public String toString() {
        if (internalLocator != null) {
            return new String(internalLocator, StandardCharsets.US_ASCII);
        }
        if (internalContent != null) {
            return UGetTypeConvertedValue.getHexaDecimalString(internalContent);
        }
        return "CUBRIDBlob[internal, length=" + (upload != null ? upload.length() : 0) + "]";
    }

    @Override
    public int hashCode() {
        if (upload != null) {
            return System.identityHashCode(this);
        }
        return 31 * Arrays.hashCode(internalLocator) + Arrays.hashCode(internalContent);
    }

    @Override
    public boolean equals(Object obj) {
        if (obj instanceof CUBRIDBlob) {
            CUBRIDBlob that = (CUBRIDBlob) obj;
            if (upload != null || that.upload != null) {
                return this == that;
            }
            return Arrays.equals(internalLocator, that.internalLocator)
                    && Arrays.equals(internalContent, that.internalContent);
        }
        return false;
    }
}
