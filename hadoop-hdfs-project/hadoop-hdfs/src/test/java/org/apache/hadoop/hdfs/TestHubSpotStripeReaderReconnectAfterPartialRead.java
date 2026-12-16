/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.hadoop.hdfs;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hdfs.DFSUtilClient.CorruptedBlocks;
import org.apache.hadoop.hdfs.StripeReader.BlockReaderInfo;
import org.apache.hadoop.hdfs.client.impl.DfsClientConf;
import org.apache.hadoop.hdfs.protocol.DatanodeInfo;
import org.apache.hadoop.hdfs.protocol.ErasureCodingPolicy;
import org.apache.hadoop.hdfs.protocol.ExtendedBlock;
import org.apache.hadoop.hdfs.protocol.LocatedBlock;
import org.apache.hadoop.hdfs.util.StripedBlockUtil.AlignedStripe;
import org.apache.hadoop.hdfs.util.StripedBlockUtil.BlockReadStats;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * A remote read that fails partway through a slice reconnects in
 * {@code StripeReader#readToBuffer}, which clears the slice and reopens the
 * reader at the slice's start. The retry must read the whole slice again,
 * not only the bytes the failed attempt had not yet read.
 */
public class TestHubSpotStripeReaderReconnectAfterPartialRead {
  private static final int SLICE_LEN = 64 * 1024;
  private static final int SLICE_OFFSET_IN_BLOCK = SLICE_LEN / 2;
  private static final int PACKET_LEN = 4 * 1024;
  private static final int BYTES_BEFORE_FAILURE = 5 * PACKET_LEN;
  private static final byte SENTINEL = (byte) 0xee;

  private ThreadPoolExecutor pool;

  @Before
  public void setup() {
    HubSpotStripedReadHedgeThrottler.resetForTests();
    HubSpotStripedReadHedge.resetReloadCacheForTests();
    pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS,
        new LinkedBlockingQueue<>());
  }

  @After
  public void tearDown() {
    pool.shutdownNow();
    HubSpotStripedReadHedgeThrottler.resetForTests();
  }

  /**
   * Serves {@code block} from {@code offset} in packets, and throws once it
   * has served {@code failAfter} bytes. A negative {@code failAfter} never
   * throws.
   */
  private static BlockReader reader(byte[] block, long offset,
      int failAfter) throws IOException {
    final int[] pos = {Math.toIntExact(offset)};
    final int[] served = {0};
    BlockReader r = mock(BlockReader.class);
    when(r.read(any(ByteBuffer.class))).thenAnswer(inv -> {
      if (failAfter >= 0 && served[0] >= failAfter) {
        throw new IOException("injected failure after " + served[0]
            + " bytes");
      }
      ByteBuffer dst = inv.getArgument(0);
      int n = Math.min(Math.min(dst.remaining(), PACKET_LEN),
          block.length - pos[0]);
      if (failAfter >= 0) {
        n = Math.min(n, failAfter - served[0]);
      }
      dst.put(block, pos[0], n);
      pos[0] += n;
      served[0] += n;
      return n;
    });
    when(r.isShortCircuit()).thenReturn(false);
    return r;
  }

  @Test
  public void testReconnectAfterPartialReadFillsWholeSlice()
      throws Exception {
    final byte[] block = new byte[2 * SLICE_LEN];
    for (int i = 0; i < block.length; i++) {
      block[i] = (byte) ('a' + (i % 26));
    }
    final int chunkIndex = 0;
    ErasureCodingPolicy ecPolicy = StripedFileTestUtil.getDefaultECPolicy();
    int width = ecPolicy.getNumDataUnits() + ecPolicy.getNumParityUnits();

    DfsClientConf dfsClientConf = mock(DfsClientConf.class);
    when(dfsClientConf.getStripedReadDnMaxAttempts()).thenReturn(2);
    DFSClient client = mock(DFSClient.class);
    when(client.getConf()).thenReturn(dfsClientConf);
    when(client.getConfiguration()).thenReturn(new Configuration());
    when(client.getHedgedReadMetrics()).thenReturn(new DFSHedgedReadMetrics());

    final DatanodeInfo dn = DFSTestUtil.getLocalDatanodeInfo();
    final AtomicInteger reconnects = new AtomicInteger();
    DFSStripedInputStream in = mock(DFSStripedInputStream.class);
    when(in.getDFSClient()).thenReturn(client);
    when(in.getStripedReadsThreadPool()).thenReturn(pool);
    when(in.getSrc()).thenReturn("/striped/file");
    when(in.createBlockReader(any(), anyLong(), any(), any(), anyInt(),
        anyLong())).thenAnswer(inv -> {
          long offsetInBlock = inv.getArgument(1);
          BlockReaderInfo[] infos = inv.getArgument(3);
          int index = inv.getArgument(4);
          reconnects.incrementAndGet();
          infos[index] = new BlockReaderInfo(
              reader(block, offsetInBlock, -1), dn, offsetInBlock);
          return true;
        });

    BlockReader failing =
        reader(block, SLICE_OFFSET_IN_BLOCK, BYTES_BEFORE_FAILURE);
    BlockReaderInfo[] readerInfos = new BlockReaderInfo[width];
    readerInfos[chunkIndex] =
        new BlockReaderInfo(failing, dn, SLICE_OFFSET_IN_BLOCK);
    LocatedBlock currentBlock = new LocatedBlock(
        new ExtendedBlock("bp", 1L), new DatanodeInfo[] {dn});
    LocatedBlock[] targetBlocks = new LocatedBlock[width];
    targetBlocks[chunkIndex] = currentBlock;

    StripeReader stripeReader = new PositionStripeReader(
        new AlignedStripe(SLICE_OFFSET_IN_BLOCK, SLICE_LEN, width), ecPolicy,
        targetBlocks, readerInfos, new CorruptedBlocks(), null, in);

    ByteBuffer slice = ByteBuffer.allocate(SLICE_LEN);
    Arrays.fill(slice.array(), SENTINEL);
    ByteBufferStrategy strategy =
        new ByteBufferStrategy(slice, new ReadStatistics(), client);

    Method readCells = StripeReader.class.getDeclaredMethod("readCells",
        BlockReader.class, DatanodeInfo.class, long.class, long.class,
        ByteBufferStrategy[].class, LocatedBlock.class, int.class,
        AtomicInteger.class);
    readCells.setAccessible(true);
    @SuppressWarnings("unchecked")
    Callable<BlockReadStats> task = (Callable<BlockReadStats>) readCells.invoke(
        stripeReader, failing, dn, SLICE_OFFSET_IN_BLOCK, SLICE_OFFSET_IN_BLOCK,
        new ByteBufferStrategy[] {strategy}, currentBlock, chunkIndex,
        new AtomicInteger());
    BlockReadStats stats = task.call();

    assertEquals("setup: the read did not reconnect", 1, reconnects.get());
    assertEquals(SLICE_LEN, stats.getBytesRead());
    int firstBad = -1;
    for (int i = 0; i < SLICE_LEN; i++) {
      if (slice.get(i) != block[SLICE_OFFSET_IN_BLOCK + i]) {
        firstBad = i;
        break;
      }
    }
    assertEquals("slice has wrong bytes after a reconnect, first at "
        + firstBad + " (" + BYTES_BEFORE_FAILURE
        + " bytes were read before the failure)", -1, firstBad);
    assertArrayEquals(Arrays.copyOfRange(block, SLICE_OFFSET_IN_BLOCK,
        SLICE_OFFSET_IN_BLOCK + SLICE_LEN), slice.array());
  }
}
