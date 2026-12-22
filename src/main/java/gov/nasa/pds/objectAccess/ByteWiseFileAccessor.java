// Copyright 2019, California Institute of Technology ("Caltech").
// U.S. Government sponsorship acknowledged.
//
// All rights reserved.
//
// Redistribution and use in source and binary forms, with or without
// modification, are permitted provided that the following conditions are met:
//
// * Redistributions of source code must retain the above copyright notice,
// this list of conditions and the following disclaimer.
// * Redistributions must reproduce the above copyright notice, this list of
// conditions and the following disclaimer in the documentation and/or other
// materials provided with the distribution.
// * Neither the name of Caltech nor its operating division, the Jet Propulsion
// Laboratory, nor the names of its contributors may be used to endorse or
// promote products derived from this software without specific prior written
// permission.
//
// THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
// AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
// IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
// ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
// LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
// CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
// SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
// INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
// CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
// ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
// POSSIBILITY OF SUCH DAMAGE.

package gov.nasa.pds.objectAccess;

import java.io.Closeable;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.foreign.Arena;
import java.net.URL;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Class that provides common I/O functionality for PDS data objects.
 */
public class ByteWiseFileAccessor implements Closeable {
  private static final Logger LOGGER = LoggerFactory.getLogger(ByteWiseFileAccessor.class);
  private int recordLength;
  private RandomAccessFile raf = null;
  private FileChannel fileAccessChannel = null;
  private long totalFileContentSize;

  // https://vanillajava.blogspot.com/2011/12/using-memory-mapped-file-for-huge.html
  private static final int MAPPING_SIZE = 1 << 30;
  // The below setting is used by developer to split small files into multiple chunks. Do not
  // remove.
  // Having smaller chunks will force the function handleTooSmallMapping() to be called.
  // If uncommented, do not run validate on large files as you will run out of memory.
  // private static final int MAPPING_SIZE = 317; // TODO: Uncomment by developer only to split
  // small files into multiple chunks.
  // Owns the memory mappings so that close() can unmap them deterministically instead of waiting
  // for garbage collection (a lingering mapping keeps the file open on NFS). The arena is shared
  // rather than confined because callers may close the accessor from a different thread than the
  // one that opened it; a confined arena would throw WrongThreadException in that case.
  private final Arena arena = Arena.ofShared();
  private final List<ByteBuffer> mappings = new ArrayList<>();
  private long curPosition = 0;
  private long totalBytesRead = 0;

  /**
   * Constructs a <code>ByteWiseFileAccessor</code> object which maps a region of a data file into
   * memory.
   *
   * @param file the data file
   * @param offset the offset within the data file
   * @param length the record length in bytes
   * @param records the number of records
   * @throws FileNotFoundException If <code>file</code> does not exist, is a directory rather than a
   *         regular file, or for some other reason cannot be opened for reading
   * @throws IOException If an I/O error occurs
   * @throws InvalidTableException
   * @throws MissingDataException
   * @throws IllegalArgumentException
   */
  public ByteWiseFileAccessor(File file, long offset, int length, long records)
      throws FileNotFoundException, IOException, InvalidTableException {
    this(file.toURI().toURL(), offset, length, records);
  }

  /**
   * Constructs a <code>ByteWiseFileAccessor</code> object which maps a region of a data file into
   * memory.
   *
   * @param url the data file
   * @param offset the offset within the data file
   * @param length the record length in bytes
   * @param records the number of records
   * @throws FileNotFoundException If <code>file</code> does not exist, is a directory rather than a
   *         regular file, or for some other reason cannot be opened for reading
   * @throws IOException If an I/O error occurs
   * @throws InvalidTableException
   * @throws MissingDataException
   * @throws IllegalArgumentException
   */
  public ByteWiseFileAccessor(URL url, long offset, int length, long records)
      throws FileNotFoundException, IOException, InvalidTableException {
    this(url, offset, length, records, true);
  }

  public ByteWiseFileAccessor(URL url, long offset, int length, long records, boolean checkSize)
      throws FileNotFoundException, IOException, InvalidTableException {
    this(url, offset, length, records, true, null);
  }

  /**
   * Constructs a <code>ByteWiseFileAccessor</code> object which maps a region of a data file into
   * memory.
   *
   * @param url the data file
   * @param offset the offset within the data file
   * @param length the record length in bytes
   * @param records the number of records
   * @param checkSize check that the size of the data file is equal to the size of the table (length
   *        * records) + offset.
   * @throws FileNotFoundException If <code>file</code> does not exist, is a directory rather than a
   *         regular file, or for some other reason cannot be opened for reading
   * @throws IOException If an I/O error occurs
   * @throws InvalidTableException
   * @throws MissingDataException
   */
  public ByteWiseFileAccessor(URL url, long offset, int length, long records, boolean checkSize,
      RandomAccessFile raf) throws FileNotFoundException, IOException, InvalidTableException {
    this.raf = raf;
    if (this.raf == null) {
      try {
        File dataFile = new File(url.toURI());
        this.raf = new RandomAccessFile(dataFile, "r");
      } catch (java.net.URISyntaxException ex) {
        LOGGER.error("URI Syntax Error.", ex);
        // ex.printStackTrace();
        // throw ex;
      }
    }

    this.fileAccessChannel = this.raf.getChannel();
    boolean initialized = false;
    try {
      initializeAccessor(url, offset, length, records, checkSize);
      initialized = true;
    } finally {
      if (!initialized) {
        releaseMappings();
        try {
          this.raf.close();
        } catch (IOException ex) {
          // Do not mask the initialization failure that is propagating.
          LOGGER.warn("Failed to close the data file after an initialization failure.", ex);
        }
      }
    }
  }

  private void initializeAccessor(URL url, long offset, int length, long records, boolean checkSize)
      throws FileNotFoundException, IOException, InvalidTableException {
    this.recordLength = length;
    this.totalBytesRead = 0;

    try {
      // issue_189: handle the buffer size > 2GB to read a huge file

      this.totalFileContentSize = this.fileAccessChannel.size();

      long expectedBytesToRead, actualBytesToRead;
      expectedBytesToRead = length * records;
      long fileSizeMinusOffset = Math.max(0, this.totalFileContentSize - offset);

      actualBytesToRead = expectedBytesToRead;

      if (expectedBytesToRead <= 0 || expectedBytesToRead > fileSizeMinusOffset) {
        actualBytesToRead = fileSizeMinusOffset;
      }

      // https://stackoverflow.com/questions/55300976/memory-mapping-huge-files-in-java
      long tmpSize = actualBytesToRead;
      for (long offset2 = 0; offset2 < actualBytesToRead; offset2 += MAPPING_SIZE) {
        long size2 = Math.min(tmpSize, MAPPING_SIZE);
        mappings.add(this.fileAccessChannel
            .map(FileChannel.MapMode.READ_ONLY, (offset2 + offset), size2, this.arena)
            .asByteBuffer());
        tmpSize -= size2;
        LOGGER.debug("ByteWiseFileAccessor: mappings.add: offset2,offset {},{}", offset2, offset);
        LOGGER.debug("ByteWiseFileAccessor: mappings.add: size2,mappings.size {},{}", size2,
            mappings.size());
      }

      int bytesRead = 0;
      for (int i = 0; i < mappings.size(); i++) {
        bytesRead = mappings.get(i).capacity();
        totalBytesRead += bytesRead;
        LOGGER.debug("ByteWiseFileAccessor: i,bytesRead,totalBytesRead " + Integer.toString(i) + ","
            + Long.toString(bytesRead) + "," + Long.toString(totalBytesRead));
      }
      this.curPosition = 0;

      // if for whatever reason we don't read in sufficient bytes
      if (this.totalBytesRead < expectedBytesToRead) {
        if (expectedBytesToRead > fileSizeMinusOffset) {
          if ((fileSizeMinusOffset / length) * length == fileSizeMinusOffset)
            throw new InvalidTableException(
                "Data object is truncated. Expected bytes as defined by label: " + expectedBytesToRead
                    + " (" + records + " records times " + length + " bytes per record)" + ", Actual bytes in file: "
                    + fileSizeMinusOffset + " (" + (fileSizeMinusOffset / length) + " records times " + length + " bytes per record)");
          if ((fileSizeMinusOffset / records) * records == fileSizeMinusOffset)
              throw new InvalidTableException(
                      "Data object is truncated. Expected bytes as defined by label: " + expectedBytesToRead
                          + " (" + records + " records times " + length + " bytes per record)" + ", Actual bytes in file: "
                          + fileSizeMinusOffset + " (" + records + " records times " + (fileSizeMinusOffset/records) + " bytes per record)");
          throw new InvalidTableException(
                  "Data object is truncated. Expected bytes as defined by label: " + expectedBytesToRead
                      + " (" + records + " records times " + length + " bytes per record)" + ", Actual bytes in file: "
                      + fileSizeMinusOffset + " (" + ((float)(fileSizeMinusOffset) / (float)length) + " records times " + length + " bytes per record)"
                      + " OR (" + records + " records times " + ((float)fileSizeMinusOffset / (float)records) + " bytes per record)");
        } else {
          throw new InvalidTableException("Expected to read in " + expectedBytesToRead
              + " bytes but only " + totalBytesRead + " bytes were read for " + url.toString());
        }
      }

      LOGGER.debug("ByteWiseFileAccessor: url {}", url);
      LOGGER.debug("ByteWiseFileAccessor: fileSize,sizeToRead {},{}", url, expectedBytesToRead);
      LOGGER.debug("ByteWiseFileAccessor: totalBytesRead {}", this.totalBytesRead);
      LOGGER.debug("ByteWiseFileAccessor: mappings.size() {}", mappings.size());
    } catch (java.nio.channels.NonWritableChannelException ex) {
      // don't do anything
      // ex.printStackTrace();
    } catch (FileNotFoundException ex) {
      LOGGER.error("The file '" + url.toString() + "' is not found. ", ex);
      throw ex;
    } catch (IOException ex) {
      LOGGER.error("I/O error.", ex);
      throw ex;
    }
  }

  private void handleTooSmallMapping(long recordNum, ByteBuffer first, int mapN, byte[] target) {
    LOGGER.info("Record number {} spanning over two mappings.  Will perform an extra read.",
        recordNum);
    if (mapN + 1 >= this.mappings.size()) {
      LOGGER.error("Expecting another mapping of file content while reading record " + recordNum);
      // The allocating read historically returned a zero-filled record in this case.
      Arrays.fill(target, (byte) 0);
      return;
    }
    int firstLength = first.remaining();
    first.get(target, 0, firstLength);
    ByteBuffer next = this.mappings.get(mapN + 1);
    ((Buffer) next).position(0);
    next.get(target, firstLength, target.length - firstLength);
  }

  private boolean readFullRecord(long recordNum, byte[] target) {
    long fileOffset = (recordNum - 1) * this.recordLength;
    int mapN = (int) (fileOffset / MAPPING_SIZE);
    int offN = (int) (fileOffset % MAPPING_SIZE);

    if (fileOffset < 0 || mapN < 0) {
      LOGGER.error("Negative fileOffset or index of mappings list.");
      return false;
    }

    ByteBuffer mapping = mappings.get(mapN);
    ((Buffer) mapping).position(offN);
    if (mapping.remaining() >= target.length) {
      mapping.get(target);
    } else {
      handleTooSmallMapping(recordNum, mapping, mapN, target);
    }
    return true;
  }

  /**
   * Reads a full fixed-width record into a buffer owned by the caller. Returns the buffer (or
   * {@code null} for a negative computed address), unless the existing virtual read is required.
   */
  byte[] readFixedRecordInto(long recordNum, byte[] target) {
    // A TableReader subclass may replace the protected accessor with its own implementation.
    if (getClass() != ByteWiseFileAccessor.class || target.length != this.recordLength) {
      return readRecordBytes(recordNum, 0, target.length);
    }
    ensureOpen();
    assert recordNum > 0;
    return readFullRecord(recordNum, target) ? target : null;
  }

  /**
   * Reads <code>length</code> bytes of data from a specified record at the given offset.
   *
   * @param recordNum the record number to read bytes from (1-relative)
   * @param offset an offset within the record
   * @param length the number of bytes to read from the record
   * @return an array of bytes
   */
  public byte[] readRecordBytes(long recordNum, int offset, int length) {
    ensureOpen();
    assert recordNum > 0;
    byte[] buf = new byte[this.recordLength];
    if (!readFullRecord(recordNum, buf)) {
      return null;
    }
    byte[] result = offset == 0 && length == buf.length
        ? buf : Arrays.copyOfRange(buf, offset, offset + length);
    if (LOGGER.isDebugEnabled()) {
      LOGGER.debug("readRecordBytes:recordNum,offset,length {},{},{}", recordNum, offset, length);
      LOGGER.debug("readRecordBytes: bytesToReturn '{}'", new String(result));
    }
    return result;
  }

  /**
   * Reads a byte from the buffer.
   * 
   * @return A byte.
   */
  public byte readByte() {
    ensureOpen();
    int mapN = (int) (this.curPosition / MAPPING_SIZE);
    int offN = (int) (this.curPosition % MAPPING_SIZE);
    this.curPosition++;
    return mappings.get(mapN).get(offN);
  }

  /**
   * Reads up to len bytes starting from the current position into the provided buffer.
   * Returns the number of bytes actually read, or -1 if at end of data.
   *
   * @param buf the buffer to read bytes into
   * @param off the offset within buf to start writing at
   * @param len the maximum number of bytes to read
   * @return the number of bytes actually read, or -1 if at end of data
   */
  public int readBytes(byte[] buf, int off, int len) {
    ensureOpen();
    if (this.curPosition >= this.totalBytesRead) {
      return -1;
    }
    int bytesRead = 0;
    while (bytesRead < len && this.curPosition < this.totalBytesRead) {
      int mapN = (int) (this.curPosition / MAPPING_SIZE);
      int offN = (int) (this.curPosition % MAPPING_SIZE);
      ByteBuffer mapping = mappings.get(mapN);
      // Calculate how many bytes we can read from this mapping in one go
      int remainingInMapping = mapping.capacity() - offN;
      int remainingToRead = len - bytesRead;
      int remainingInFile = (int) Math.min(this.totalBytesRead - this.curPosition, Integer.MAX_VALUE);
      int toRead = Math.min(Math.min(remainingInMapping, remainingToRead), remainingInFile);
      // Bulk get from the ByteBuffer - use a duplicate to avoid mutating the shared position
      ByteBuffer dup = mapping.duplicate();
      ((Buffer) dup).position(offN);
      dup.get(buf, off + bytesRead, toRead);
      this.curPosition += toRead;
      bytesRead += toRead;
    }
    return bytesRead > 0 ? bytesRead : -1;
  }

  /**
   * Marks the buffer.
   * 
   */
  public void mark() {
    ensureOpen();
    int mapN = (int) (this.curPosition / MAPPING_SIZE);
    ((Buffer) mappings.get(mapN)).mark();
  }

  /**
   * Resets the buffer.
   * 
   */
  public void reset() {
    ensureOpen();
    // reset all buffer??
    for (ByteBuffer mapping : mappings) {
      ((Buffer) mapping).reset();
    }
  }

  /**
   * Checks to see if the buffer can still be read.
   * 
   * @return 'true' if there are more bytes to be read. 'false' otherwise.
   */
  public boolean hasRemaining() {
    LOGGER.debug("hasRemaining: totalBytesRead {}", totalBytesRead);
    if ((this.totalBytesRead - this.curPosition) == 0) {
      return false;
    }
    return true;
  }

  public long getCurrentPosition() {
    return this.curPosition;
  }

  public long getTotalFileContentSize() {
    return this.totalFileContentSize;
  }

  public long getTotalBytesRead() {
    return this.totalBytesRead;
  }

  @Override
  public void close() throws IOException {
    if (!this.arena.scope().isAlive()) {
      return;
    }
    LOGGER.debug("Closing ByteWiseFileAccessor");
    try {
      releaseMappings();
    } finally {
      this.raf.close();
    }
  }

  private void ensureOpen() {
    if (!this.arena.scope().isAlive()) {
      throw new IllegalStateException("ByteWiseFileAccessor is closed");
    }
  }

  /**
   * Unmaps all memory mappings. Safe to call more than once; reads after this throw {@link
   * IllegalStateException}.
   */
  private void releaseMappings() {
    if (this.arena.scope().isAlive()) {
      this.arena.close();
    }
    this.mappings.clear();
  }

  public RandomAccessFile getRandomAccessFile() {
    return raf;
  }
}
