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
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
 * A hedged straggler that does not stop within the quiesce timeout must still
 * be waited for before the positional read returns, because its chunk wraps
 * the caller's buffer.
 *
 * <p>The straggler is driven onto the reconnect path in
 * {@code StripeReader#readToBuffer}: its DataNode stalls the first transfer
 * past the client socket timeout, and the client fault injector then holds the
 * reconnect inside {@code createBlockReader} without responding to interrupts,
 * standing in for a worker thread that is slow to unwind.
 */
public class TestHubSpotStripedReadHedgeUnstoppedStraggler {
  private static final Logger LOG = LoggerFactory.getLogger(
      TestHubSpotStripedReadHedgeUnstoppedStraggler.class);

  private static final int SOCKET_TIMEOUT_MS = 300;
  private static final long HEDGE_THRESHOLD_MS = 600;
  private static final long QUIESCE_TIMEOUT_MS = 100;
  private static final long FIRST_TRANSFER_STALL_MS = 3000;
  private static final long RECONNECT_HOLD_MS = 2000;
  private static final int PREAD_LEN = 64 * 1024;

  private MiniDFSCluster cluster;
  private DistributedFileSystem fs;
  private Configuration conf;
  private ErasureCodingPolicy ecPolicy;
  private final Path dirPath = new Path("/striped");
  private final Path filePath = new Path(dirPath, "file");

  @Rule
  public Timeout globalTimeout = new Timeout(120000);

  @Before
  public void setup() throws IOException {
    HubSpotStripedReadHedgeThrottler.resetForTests();
    HubSpotStripedReadHedge.resetReloadCacheForTests();
    ecPolicy = StripedFileTestUtil.getDefaultECPolicy();
    conf = new Configuration();
    conf.setLong(DFSConfigKeys.DFS_BLOCK_SIZE_KEY,
        4L * ecPolicy.getCellSize());
    conf.setInt("dfs.client.read.striped.threadpool.size",
        (ecPolicy.getNumDataUnits() + ecPolicy.getNumParityUnits()) * 4);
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

  private byte[] writeFile() throws Exception {
    int length = 4 * ecPolicy.getCellSize() * ecPolicy.getNumDataUnits();
    byte[] expected = new byte[length];
    for (int i = 0; i < length; i++) {
      expected[i] = (byte) ('a' + (i % 26));
    }
    DFSTestUtil.writeFile(fs, filePath, expected);
    StripedFileTestUtil.waitBlockGroupsReported(fs, filePath.toString());
    return expected;
  }

  /** Data unit 1 of the first block group, and the DataNode serving it. */
  private static final int TARGET_INDEX = 1;

  private String uuidServingTargetIndex() throws IOException {
    LocatedBlocks blocks = fs.getClient().getLocatedBlocks(
        filePath.toString(), 0, Long.MAX_VALUE);
    LocatedStripedBlock lsb =
        (LocatedStripedBlock) blocks.getLocatedBlocks().get(0);
    byte[] indices = lsb.getBlockIndices();
    for (int i = 0; i < indices.length; i++) {
      if (indices[i] == TARGET_INDEX) {
        return lsb.getLocations()[i].getDatanodeUuid();
      }
    }
    throw new IllegalStateException("no location for index " + TARGET_INDEX);
  }

  /** What the straggler's worker thread did, and when. */
  private static final class Straggler {
    final AtomicInteger creations = new AtomicInteger();
    final AtomicBoolean heldInReconnect = new AtomicBoolean();
    final AtomicBoolean leftReconnect = new AtomicBoolean();
    final AtomicBoolean interruptedWhileHeld = new AtomicBoolean();
    final AtomicLong leftAtMs = new AtomicLong();
  }

  private Straggler installFaults(final String targetUuid) {
    final AtomicBoolean stalled = new AtomicBoolean();
    DataNodeFaultInjector.set(new DataNodeFaultInjector() {
      @Override
      public void delayBlockTransfer(String datanodeUuid) {
        if (!targetUuid.equals(datanodeUuid)
            || !stalled.compareAndSet(false, true)) {
          return;
        }
        try {
          Thread.sleep(FIRST_TRANSFER_STALL_MS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    });
    final Straggler s = new Straggler();
    DFSClientFaultInjector.set(new DFSClientFaultInjector() {
      @Override
      public void onCreateBlockReader(LocatedBlock block, int chunkIndex,
          long offset, long length) {
        if (chunkIndex != TARGET_INDEX || s.creations.incrementAndGet() != 2) {
          return;
        }
        // Second creation for the target chunk is the reconnect after the
        // stalled transfer timed out. Hold it without responding to the
        // hedge's interrupt, then restore the interrupt status.
        s.heldInReconnect.set(true);
        long deadline = Time.monotonicNow() + RECONNECT_HOLD_MS;
        boolean interrupted = false;
        long left;
        while ((left = deadline - Time.monotonicNow()) > 0) {
          try {
            Thread.sleep(left);
          } catch (InterruptedException e) {
            interrupted = true;
          }
        }
        s.interruptedWhileHeld.set(interrupted);
        s.leftAtMs.set(Time.monotonicNow());
        s.leftReconnect.set(true);
        if (interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    });
    return s;
  }

  private FileSystem hedgingClient() throws IOException {
    Configuration clientConf = new Configuration(conf);
    clientConf.setLong("dfs.client.hubspot.striped.read.hedge.threshold.millis",
        HEDGE_THRESHOLD_MS);
    clientConf.setLong(
        "dfs.client.hubspot.striped.read.hedge.quiesce.timeout.millis",
        QUIESCE_TIMEOUT_MS);
    clientConf.setInt(HdfsClientConfigKeys.DFS_CLIENT_SOCKET_TIMEOUT_KEY,
        SOCKET_TIMEOUT_MS);
    // Production hdfs-site.xml sets 2, which enables the reconnect.
    clientConf.setInt(
        HdfsClientConfigKeys.StripedRead.DATANODE_MAX_ATTEMPTS, 2);
    return FileSystem.newInstance(cluster.getURI(0), clientConf);
  }

  /**
   * The documented invariant: a stripe does not return while a read it
   * issued can still write into the caller's buffer.
   */
  @Test
  public void testPreadWaitsForStragglerThatMissedQuiesce() throws Exception {
    byte[] expected = writeFile();
    int offset = TARGET_INDEX * ecPolicy.getCellSize();
    Straggler s = installFaults(uuidServingTargetIndex());
    long hedgesBefore = fs.getClient().getHedgedReadMetrics()
        .getHedgedReadOps();
    long winsBefore = fs.getClient().getHedgedReadMetrics()
        .getHedgedReadWins();

    byte[] buf = new byte[PREAD_LEN];
    try (FileSystem client = hedgingClient();
         FSDataInputStream in = client.open(filePath)) {
      long start = Time.monotonicNow();
      in.readFully(offset, buf, 0, PREAD_LEN);
      long returnedAt = Time.monotonicNow();
      boolean stragglerStillHeld =
          s.heldInReconnect.get() && !s.leftReconnect.get();
      LOG.info("pread returned after {}ms; straggler held={} left={} "
              + "hedges={} wins={}", returnedAt - start,
          s.heldInReconnect.get(), s.leftReconnect.get(),
          fs.getClient().getHedgedReadMetrics().getHedgedReadOps()
              - hedgesBefore,
          fs.getClient().getHedgedReadMetrics().getHedgedReadWins()
              - winsBefore);

      assertTrue("setup: the straggler never reached the reconnect",
          s.heldInReconnect.get());
      assertEquals("setup: expected exactly one hedge", 1,
          fs.getClient().getHedgedReadMetrics().getHedgedReadOps()
              - hedgesBefore);
      assertArrayEquals("pread returned wrong bytes",
          Arrays.copyOfRange(expected, offset,
              offset + PREAD_LEN), buf);
      assertTrue("pread returned while its hedged straggler was still "
              + "running and holding a slice of the caller's buffer",
          !stragglerStillHeld);
    } finally {
      waitForStraggler(s);
    }
  }

  /**
   * The user-visible consequence: once the pread has returned, the caller
   * owns its buffer again (HBase recycles it for the next block), so nothing
   * may write into it afterwards.
   */
  @Test
  public void testNoWritesToCallerBufferAfterPreadReturns() throws Exception {
    byte[] expected = writeFile();
    int offset = TARGET_INDEX * ecPolicy.getCellSize();
    Straggler s = installFaults(uuidServingTargetIndex());

    byte[] buf = new byte[PREAD_LEN];
    try (FileSystem client = hedgingClient();
         FSDataInputStream in = client.open(filePath)) {
      in.readFully(offset, buf, 0, PREAD_LEN);
      assertArrayEquals("pread returned wrong bytes",
          Arrays.copyOfRange(expected, offset,
              offset + PREAD_LEN), buf);
      // The caller reuses its buffer.
      Arrays.fill(buf, (byte) 0);
      waitForStraggler(s);
      // Give the released straggler time to finish its read.
      Thread.sleep(2000);
      int written = 0;
      for (byte b : buf) {
        if (b != 0) {
          written++;
        }
      }
      LOG.info("bytes written into the caller's buffer after return: {} of {}"
          + " (straggler interrupted while held: {})", written, PREAD_LEN,
          s.interruptedWhileHeld.get());
      assertEquals("a read kept writing into the caller's buffer after the "
          + "pread returned", 0, written);
    } finally {
      waitForStraggler(s);
    }
  }

  /**
   * A positional read spanning two stripe rows gives each
   * internal block's chunk two slices of the caller's buffer. If the first
   * slice's read times out and reconnects, the second slice must still get
   * its own bytes. Hedging is off, so this is the reconnect path alone.
   */
  @Test
  public void testReconnectInMultiSliceChunkReturnsCorrectBytes()
      throws Exception {
    byte[] expected = writeFile();
    final String targetUuid = uuidServingTargetIndex();
    final AtomicBoolean stalled = new AtomicBoolean();
    DataNodeFaultInjector.set(new DataNodeFaultInjector() {
      @Override
      public void delayBlockTransfer(String datanodeUuid) {
        if (!targetUuid.equals(datanodeUuid)
            || !stalled.compareAndSet(false, true)) {
          return;
        }
        try {
          Thread.sleep(FIRST_TRANSFER_STALL_MS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    });
    Configuration clientConf = new Configuration(conf);
    clientConf.setInt(HdfsClientConfigKeys.DFS_CLIENT_SOCKET_TIMEOUT_KEY,
        SOCKET_TIMEOUT_MS);
    clientConf.setInt(
        HdfsClientConfigKeys.StripedRead.DATANODE_MAX_ATTEMPTS, 2);
    int len = 2 * ecPolicy.getCellSize() * ecPolicy.getNumDataUnits();
    byte[] buf = new byte[len];
    try (FileSystem client =
             FileSystem.newInstance(cluster.getURI(0), clientConf);
         FSDataInputStream in = client.open(filePath)) {
      in.readFully(0, buf, 0, len);
    }
    assertTrue("setup: the target DataNode's transfer never stalled",
        stalled.get());
    int firstBad = -1;
    int bad = 0;
    for (int i = 0; i < len; i++) {
      if (buf[i] != expected[i]) {
        bad++;
        if (firstBad < 0) {
          firstBad = i;
        }
      }
    }
    LOG.info("multi-slice reconnect: {} wrong bytes of {}, first at {} "
        + "(cell {})", bad, len, firstBad,
        firstBad < 0 ? -1 : firstBad / ecPolicy.getCellSize());
    if (firstBad >= 0) {
      int cell = ecPolicy.getCellSize();
      int badCell = firstBad / cell;
      // Same internal block, one stripe row earlier.
      int sameBlockRowEarlier = badCell - ecPolicy.getNumDataUnits();
      boolean holdsEarlierRow = sameBlockRowEarlier >= 0 && Arrays.equals(
          Arrays.copyOfRange(buf, badCell * cell, (badCell + 1) * cell),
          Arrays.copyOfRange(expected, sameBlockRowEarlier * cell,
              (sameBlockRowEarlier + 1) * cell));
      LOG.info("wrong cell {} holds the bytes of cell {}: {}", badCell,
          sameBlockRowEarlier, holdsEarlierRow);
    }
    assertEquals("pread returned wrong bytes after a reconnect", 0, bad);
  }

  private static void waitForStraggler(Straggler s)
      throws InterruptedException {
    long deadline = Time.monotonicNow() + RECONNECT_HOLD_MS + 5000;
    while (s.heldInReconnect.get() && !s.leftReconnect.get()
        && Time.monotonicNow() < deadline) {
      Thread.sleep(20);
    }
  }
}
