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

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
 * A hedged straggler on a decode
 * scratch buffer misses the quiesce timeout, is left running, and then finishes
 * writing its whole buffer. Its future was already cancelled, so the result
 * comes back CANCELLED, readStripeImpl treats it as a failure and marks the
 * chunk MISSING, and the full scratch buffer becomes a decode output with no
 * room left: the decoder throws HadoopIllegalArgumentException out of pread.
 *
 * <p>pread(0, 64 KB) of cell 0 with data unit 0 failing, so the stripe decodes.
 * Data unit 1, a scratch read, stalls past the socket timeout, and its
 * reconnect is held while it swallows the hedge's interrupt. That stands in
 * for the stress-test case, where the interrupt landed while the worker was
 * copying an already-received packet rather than blocked in NIO.
 */
public class TestHubSpotStripedReadHedgeCancelledStraggler {
  private static final Logger LOG = LoggerFactory.getLogger(
      TestHubSpotStripedReadHedgeCancelledStraggler.class);

  private static final int MASK = 0x2D000000;
  private static final int SOCKET_TIMEOUT_MS = 200;
  private static final long HEDGE_THRESHOLD_MS = 400;
  private static final long QUIESCE_TIMEOUT_MS = 50;
  private static final long FIRST_TRANSFER_STALL_MS = 3000;
  private static final long RECONNECT_HOLD_MS = 1000;
  private static final int PREAD_LEN = 64 * 1024;

  private MiniDFSCluster cluster;
  private DistributedFileSystem fs;
  private Configuration conf;
  private ErasureCodingPolicy ecPolicy;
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
    int cellSize = ecPolicy.getCellSize();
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
    LocatedStripedBlock lsb =
        (LocatedStripedBlock) blocks.getLocatedBlocks().get(0);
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
  public void testCancelledStragglerThatFinishesDoesNotBreakTheDecode()
      throws Exception {
    final String failingUuid = uuidOfIndex.get(0);
    final String stalledUuid = uuidOfIndex.get(1);
    final AtomicBoolean stallArmed = new AtomicBoolean(true);
    DataNodeFaultInjector.set(new DataNodeFaultInjector() {
      @Override
      public void delayReadBlock(String datanodeUuid) {
        if (datanodeUuid.equals(failingUuid)) {
          throw new RuntimeException("injected: data unit 0 unavailable");
        }
      }

      @Override
      public void delayBlockTransfer(String datanodeUuid) {
        if (datanodeUuid.equals(stalledUuid)
            && stallArmed.compareAndSet(true, false)) {
          try {
            Thread.sleep(FIRST_TRANSFER_STALL_MS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
      }
    });
    final AtomicInteger creations = new AtomicInteger();
    final AtomicBoolean swallowedInterrupt = new AtomicBoolean();
    DFSClientFaultInjector.set(new DFSClientFaultInjector() {
      @Override
      public void onCreateBlockReader(LocatedBlock block, int chunkIndex,
          long offset, long length) {
        if (chunkIndex != 1 || creations.incrementAndGet() != 2) {
          return;
        }
        long deadline = Time.monotonicNow() + RECONNECT_HOLD_MS;
        long left;
        while ((left = deadline - Time.monotonicNow()) > 0) {
          try {
            Thread.sleep(left);
          } catch (InterruptedException e) {
            swallowedInterrupt.set(true);
          }
        }
      }
    });

    Configuration clientConf = new Configuration(conf);
    clientConf.setLong(HubSpotStripedReadHedge.THRESHOLD_MILLIS_KEY,
        HEDGE_THRESHOLD_MS);
    clientConf.setLong(HubSpotStripedReadHedge.QUIESCE_TIMEOUT_MILLIS_KEY,
        QUIESCE_TIMEOUT_MS);
    clientConf.setInt(HdfsClientConfigKeys.DFS_CLIENT_SOCKET_TIMEOUT_KEY,
        SOCKET_TIMEOUT_MS);
    clientConf.setInt(HdfsClientConfigKeys.StripedRead.DATANODE_MAX_ATTEMPTS,
        2);

    try (FileSystem client = FileSystem.newInstance(cluster.getURI(0),
        clientConf);
        FSDataInputStream in = client.open(filePath)) {
      DFSClient dfsClient = ((DistributedFileSystem) client).getClient();
      ByteBuffer buf = ByteBuffer.allocateDirect(PREAD_LEN);
      in.readFully(0, buf);
      int wrong = 0;
      for (int i = 0; i < PREAD_LEN; i++) {
        if (buf.get(i) != expected[i]) {
          wrong++;
        }
      }
      LOG.info("CANCELLED STRAGGLER RESULT: reconnect held={} swallowed "
              + "interrupt={} hedges={} wins={} wrong={}",
          creations.get() >= 2, swallowedInterrupt.get(),
          dfsClient.getHedgedReadMetrics().getHedgedReadOps(),
          dfsClient.getHedgedReadMetrics().getHedgedReadWins(), wrong);
      assertTrue("setup: data unit 1 never reached its reconnect",
          creations.get() >= 2);
      assertTrue("setup: the hedge never interrupted the straggler",
          swallowedInterrupt.get());
      assertEquals("wrong bytes", 0, wrong);
    }
  }
}
