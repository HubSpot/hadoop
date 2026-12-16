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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FSDataInputStream;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.hdfs.client.HdfsClientConfigKeys;
import org.apache.hadoop.hdfs.protocol.ErasureCodingPolicy;
import org.apache.hadoop.hdfs.protocol.LocatedBlock;
import org.apache.hadoop.hdfs.protocol.LocatedBlocks;
import org.apache.hadoop.hdfs.protocol.LocatedStripedBlock;
import org.apache.hadoop.hdfs.server.datanode.DataNodeFaultInjector;
import org.apache.hadoop.io.ByteBufferPool;
import org.apache.hadoop.test.GenericTestUtils;
import org.apache.hadoop.util.Time;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A stripe that throws MissingBlocksException while one of its
 * reads is still running. The stripe never hedged, so stopOutstandingReads only
 * cancels that read with cancel(false) and does not wait for it, and
 * PositionStripeReader#close then returns the codingBuffer the read is writing
 * into to the shared striped read buffer pool.
 *
 * <p>Read A, pread(0, 64 KB) of cell 0: data units 0-3 fail fast, which is one
 * more than the parity count, while data unit 4's DataNode stalls its first
 * transfer for {@link #STALL_MS}. Read B, on another stream and thread, starts
 * once A has thrown and needs a decode at another stripe row; its data unit 5
 * reader creation is held so B decodes after A's stalled read lands.
 */
public class TestHubSpotStripedReadStripeThrowsStraggler {
  private static final Logger LOG = LoggerFactory.getLogger(
      TestHubSpotStripedReadStripeThrowsStraggler.class);

  private static final int MASK = 0x3C000000;
  private static final long STALL_MS = 1500;
  private static final long FAIL_DELAY_MS = 100;
  private static final long B_START_AFTER_STALL_MS = 600;
  private static final long B_HOLD_MS = 2500;
  private static final int PREAD_LEN = 64 * 1024;

  private MiniDFSCluster cluster;
  private DistributedFileSystem fs;
  private Configuration conf;
  private ErasureCodingPolicy ecPolicy;
  private int cellSize;
  private final Path dirPath = new Path("/striped");
  private final Path filePath = new Path(dirPath, "file");
  private byte[] expected;
  private final Map<Integer, String> uuidOfIndex = new HashMap<>();

  @Rule
  public Timeout globalTimeout = new Timeout(120000);

  @Before
  public void setup() throws Exception {
    HubSpotStripedReadHedgeThrottler.resetForTests();
    HubSpotStripedReadHedge.resetReloadCacheForTests();
    ecPolicy = StripedFileTestUtil.getDefaultECPolicy();
    cellSize = ecPolicy.getCellSize();
    conf = new Configuration();
    conf.setLong(DFSConfigKeys.DFS_BLOCK_SIZE_KEY, 4L * cellSize);
    conf.setInt("dfs.client.read.striped.threadpool.size", 36);
    conf.set(MiniDFSCluster.HDFS_MINIDFS_BASEDIR,
        GenericTestUtils.getRandomizedTempPath());
    cluster = new MiniDFSCluster.Builder(conf)
        .numDataNodes(ecPolicy.getNumDataUnits() + ecPolicy.getNumParityUnits())
        .build();
    cluster.waitActive();
    fs = cluster.getFileSystem();
    fs.enableErasureCodingPolicy(ecPolicy.getName());
    fs.mkdirs(dirPath);
    fs.setErasureCodingPolicy(dirPath, ecPolicy.getName());

    int length = 4 * cellSize * ecPolicy.getNumDataUnits();
    expected = new byte[length];
    ByteBuffer bb = ByteBuffer.wrap(expected);
    for (int w = 0; w < length / 4; w++) {
      bb.putInt(w ^ MASK);
    }
    DFSTestUtil.writeFile(fs, filePath, expected);
    StripedFileTestUtil.waitBlockGroupsReported(fs, filePath.toString());

    LocatedBlocks blocks = fs.getClient().getLocatedBlocks(
        filePath.toString(), 0, Long.MAX_VALUE);
    LocatedBlock first = blocks.getLocatedBlocks().get(0);
    LocatedStripedBlock lsb = (LocatedStripedBlock) first;
    byte[] indices = lsb.getBlockIndices();
    for (int i = 0; i < indices.length; i++) {
      uuidOfIndex.put(Integer.valueOf(indices[i]),
          lsb.getLocations()[i].getDatanodeUuid());
    }
  }

  @After
  public void tearDown() {
    DataNodeFaultInjector.set(new DataNodeFaultInjector());
    DFSClientFaultInjector.set(new DFSClientFaultInjector());
    HubSpotStripedReadHedgeThrottler.resetForTests();
    if (cluster != null) {
      cluster.shutdown();
      cluster = null;
    }
  }

  @Test
  public void testHedgingOff() throws Exception {
    runScenario(0);
  }

  /**
   * Hedging enabled, with a threshold no read here reaches: the stripe never
   * hedges, which is the case stopOutstandingReads does not wait in.
   */
  @Test
  public void testHedgingOnButStripeNeverHedges() throws Exception {
    runScenario(30_000);
  }

  private void runScenario(long thresholdMs) throws Exception {
    final Set<String> failing = Collections.newSetFromMap(
        new ConcurrentHashMap<>());
    for (int i = 0; i < 4; i++) {
      failing.add(uuidOfIndex.get(i));
    }
    final String stalledUuid = uuidOfIndex.get(4);
    final AtomicBoolean stallArmed = new AtomicBoolean(true);
    final CountDownLatch stallEntered = new CountDownLatch(1);
    final AtomicLong stallLeftAt = new AtomicLong();
    final AtomicLong aStripeThrewAt = new AtomicLong();

    DataNodeFaultInjector.set(new DataNodeFaultInjector() {
      @Override
      public void delayReadBlock(String datanodeUuid) {
        if (failing.contains(datanodeUuid)) {
          // Late enough that data unit 4 has finished creating its reader and
          // is streaming when the stripe throws, even when readers are
          // created inside the read tasks.
          try {
            Thread.sleep(FAIL_DELAY_MS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          throw new RuntimeException("injected: fail read for " + datanodeUuid);
        }
      }

      @Override
      public void delayBlockTransfer(String datanodeUuid) {
        if (datanodeUuid.equals(stalledUuid)
            && stallArmed.compareAndSet(true, false)) {
          stallEntered.countDown();
          try {
            Thread.sleep(STALL_MS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          stallLeftAt.set(Time.monotonicNow());
        }
      }
    });
    final long rowOneOffsetInBlock = cellSize;
    final AtomicBoolean bHeld = new AtomicBoolean();
    DFSClientFaultInjector.set(new DFSClientFaultInjector() {
      @Override
      public void onCreateBlockReader(LocatedBlock block, int chunkIndex,
          long offset, long length) {
        if (chunkIndex == 5 && offset == rowOneOffsetInBlock
            && bHeld.compareAndSet(false, true)) {
          try {
            Thread.sleep(B_HOLD_MS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
      }
    });

    Configuration clientConf = new Configuration(conf);
    clientConf.setLong(HubSpotStripedReadHedge.THRESHOLD_MILLIS_KEY,
        thresholdMs);
    clientConf.setInt(HdfsClientConfigKeys.StripedRead.DATANODE_MAX_ATTEMPTS,
        2);
    clientConf.setLong(HubSpotStripedRefetch.RETRY_WINDOW_BASE_KEY, 0);

    try (FileSystem client = FileSystem.newInstance(cluster.getURI(0),
        clientConf);
        FSDataInputStream inA = client.open(filePath);
        FSDataInputStream inB = client.open(filePath)) {
      drainStripedReadBufferPool(
          ((DistributedFileSystem) client).getClient());
      final AtomicReference<Throwable> aOutcome = new AtomicReference<>();
      final ByteBuffer aBuf = ByteBuffer.allocateDirect(PREAD_LEN);
      final AtomicLong aReturnedAt = new AtomicLong();
      Thread a = new Thread(() -> {
        try {
          inA.readFully(0, aBuf);
        } catch (Throwable t) {
          aOutcome.set(t);
        }
        aReturnedAt.set(Time.monotonicNow());
      }, "read-A");
      a.start();

      assertTrue("A's data unit 4 read never reached the stalled transfer",
          stallEntered.await(30, TimeUnit.SECONDS));
      Thread.sleep(B_START_AFTER_STALL_MS);
      // A has thrown out of its first attempt by now. Let its retries, and B,
      // see only data unit 0 failing, so both decode.
      aStripeThrewAt.set(Time.monotonicNow());
      failing.remove(uuidOfIndex.get(1));
      failing.remove(uuidOfIndex.get(2));
      failing.remove(uuidOfIndex.get(3));

      final long bOffset = (long) cellSize * ecPolicy.getNumDataUnits();
      final ByteBuffer bBuf = ByteBuffer.allocateDirect(PREAD_LEN);
      final long bStart = Time.monotonicNow();
      inB.readFully(bOffset, bBuf);
      final long bDone = Time.monotonicNow();
      a.join();

      int bWrong = countWrong(bBuf, bOffset);
      int aWrong = aOutcome.get() == null ? countWrong(aBuf, 0) : -1;
      LOG.info("STRAGGLER RESULT threshold={}ms: A outcome={} returnedAt={} "
              + "A wrong={}; stalled read left at {} (B started {}, B done {});"
              + " B wrong bytes={} of {}; {}; hedges={}",
          thresholdMs, aOutcome.get(), aReturnedAt.get(), aWrong,
          stallLeftAt.get(), bStart, bDone, bWrong, PREAD_LEN,
          describe(bBuf, bOffset), ((DistributedFileSystem) client).getClient()
              .getHedgedReadMetrics().getHedgedReadOps());
      assertTrue("B finished before the stalled read landed; no overlap",
          bDone > stallLeftAt.get());
      assertEquals("B returned wrong bytes", 0, bWrong);
      assertTrue("A did not get correct bytes or an error",
          aWrong <= 0);
    }
  }

  /**
   * The striped read buffer pool is a JVM-wide static, so earlier tests leave
   * buffers in it. Empty it so that B is handed the buffer A returns, as it
   * would be on a busy RegionServer where the pool turns over constantly.
   */
  private static void drainStripedReadBufferPool(DFSClient dfsClient) {
    ByteBufferPool pool = dfsClient.getStripedReadBufferPool();
    for (boolean direct : new boolean[] {true, false}) {
      int drained = 0;
      while (pool.getBuffer(direct, 1).capacity() != 1) {
        drained++;
      }
      LOG.info("Drained {} {} buffers from the striped read pool", drained,
          direct ? "direct" : "heap");
    }
  }

  private int countWrong(ByteBuffer buf, long off) {
    int bad = 0;
    for (int i = 0; i < PREAD_LEN; i++) {
      if (buf.get(i) != expected[(int) (off + i)]) {
        bad++;
      }
    }
    return bad;
  }

  private String describe(ByteBuffer buf, long off) {
    for (int i = 0; i + 4 <= PREAD_LEN; i += 4) {
      int got = buf.getInt(i);
      int want = ByteBuffer.wrap(expected).getInt((int) (off + i));
      if (got != want) {
        long src = 4L * (got ^ MASK);
        return "first wrong word at file offset " + (off + i) + " holds "
            + (src >= 0 && src < expected.length
                ? "bytes of file offset " + src
                : String.format("0x%08x (not file content)", got));
      }
    }
    return "no wrong words";
  }
}
