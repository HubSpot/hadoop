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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FSDataInputStream;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.hdfs.client.HdfsClientConfigKeys;
import org.apache.hadoop.hdfs.protocol.ErasureCodingPolicy;
import org.apache.hadoop.hdfs.protocol.LocatedBlock;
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
 * Randomized byte-for-byte stress of positional striped reads with and without
 * the striped read hedge, under DataNode stalls and failures, slow reader
 * creation, and a striped read pool small enough that CallerRunsPolicy runs
 * reads inline.
 *
 * <p>File content is a sequence of 4-byte words, each its own word index XOR
 * {@link #MASK}, so any misplaced bytes name the file offset they came from.
 * Caller buffers are pooled and filled with {@link #SENTINEL} between uses, so
 * a write after a read returns shows up as non-sentinel bytes.
 *
 * <p>Knobs, as system properties: {@code stress.seconds} per configuration,
 * {@code stress.threads}, {@code stress.seed}.
 */
public class TestHubSpotStripedReadHedgeStress {
  private static final Logger LOG =
      LoggerFactory.getLogger(TestHubSpotStripedReadHedgeStress.class);

  private static final int MASK = 0x5A000000;
  private static final byte SENTINEL = (byte) 0xEE;
  private static final int MIN_READ = 64 * 1024;
  private static final int MAX_READ = 1536 * 1024;
  private static final int BUF_CAPACITY = 2 * 1024 * 1024;
  private static final long RECHECK_DELAY_MS = 400;
  private static final int POOL_SIZE = 6;

  private static final int SECONDS = Integer.getInteger("stress.seconds", 180);
  private static final int THREADS = Integer.getInteger("stress.threads", 32);
  private static final long SEED = Long.getLong("stress.seed", 20261211L);
  /**
   * Scales the injected DataNode failure rates; above 1, also skips refetch
   * waits.
   */
  private static final double FAIL_SCALE =
      Double.parseDouble(System.getProperty("stress.failScale", "1"));

  private MiniDFSCluster cluster;
  private DistributedFileSystem fs;
  private Configuration conf;
  private ErasureCodingPolicy ecPolicy;
  private int cellSize;
  private final Path dirPath = new Path("/striped");
  private final Path filePath = new Path(dirPath, "file");
  private byte[] expected;

  @Rule
  public Timeout globalTimeout = new Timeout((SECONDS + 300) * 1000);

  @Before
  public void setup() throws Exception {
    HubSpotStripedReadHedgeThrottler.resetForTests();
    HubSpotStripedReadHedge.resetReloadCacheForTests();
    ecPolicy = StripedFileTestUtil.getDefaultECPolicy();
    cellSize = ecPolicy.getCellSize();
    conf = new Configuration();
    conf.setLong(DFSConfigKeys.DFS_BLOCK_SIZE_KEY, 4L * cellSize);
    // The striped read pool is a JVM-wide static sized by the first client.
    conf.setInt("dfs.client.read.striped.threadpool.size", POOL_SIZE);
    // The throttler is a JVM-wide static bound to the first conf that asks.
    conf.setInt(HubSpotStripedReadHedgeThrottler.MAX_IMPAIRED_NODES_KEY, 1000);
    conf.setInt(HubSpotStripedReadHedgeThrottler.MAX_HEDGES_PER_SECOND_KEY,
        1_000_000);
    conf.setLong(HubSpotStripedReadHedgeThrottler.COOLDOWN_MILLIS_KEY, 1);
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

    int dataUnits = ecPolicy.getNumDataUnits();
    long groupBytes = 4L * cellSize * dataUnits;
    // Two full block groups, then a partial group: one full stripe row plus a
    // partial row ending mid-cell.
    int length = Math.toIntExact(2 * groupBytes
        + (long) cellSize * dataUnits + 2L * cellSize + 333_333);
    length -= length % 4;
    expected = new byte[length];
    ByteBuffer bb = ByteBuffer.wrap(expected);
    for (int w = 0; w < length / 4; w++) {
      bb.putInt(w ^ MASK);
    }
    DFSTestUtil.writeFile(fs, filePath, expected);
    StripedFileTestUtil.waitBlockGroupsReported(fs, filePath.toString());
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
  public void testHedgingOn() throws Exception {
    Result r = run(60, false);
    assertClean(r);
  }

  @Test
  public void testHedgingOff() throws Exception {
    Result r = run(0, false);
    assertClean(r);
  }

  @Test
  public void testHedgingOnWithDataNodeChurn() throws Exception {
    Result r = run(60, true);
    assertClean(r);
  }

  private void assertClean(Result r) {
    assertTrue("too few reads to mean anything: " + r.reads,
        r.reads.get() > 1000);
    assertEquals("wrong bytes returned", 0, r.wrongReads.get());
    assertEquals("writes outside the requested range", 0,
        r.outOfRangeWrites.get());
    assertEquals("writes after the read returned", 0, r.lateWrites.get());
  }

  /** Counters for one configuration. */
  static final class Result {
    final AtomicLong reads = new AtomicLong();
    final AtomicLong bytes = new AtomicLong();
    final AtomicLong failedReads = new AtomicLong();
    final AtomicLong wrongReads = new AtomicLong();
    final AtomicLong outOfRangeWrites = new AtomicLong();
    final AtomicLong lateWrites = new AtomicLong();
    final AtomicLong rejections = new AtomicLong();
    final AtomicLong dnStalls = new AtomicLong();
    final AtomicLong dnLongStalls = new AtomicLong();
    final AtomicLong dnFailures = new AtomicLong();
    final AtomicLong slowCreates = new AtomicLong();
    final Map<String, AtomicLong> failureTypes = new ConcurrentHashMap<>();
    final List<String> samples = new ArrayList<>();

    synchronized void sample(String s) {
      if (samples.size() < 40) {
        samples.add(s);
        LOG.error("STRESS FINDING: {}", s);
      }
    }
  }

  /** A pooled caller buffer waiting out its recheck delay. */
  private static final class Quarantined implements Delayed {
    final ByteBuffer direct;
    final byte[] heap;
    final long dueMs;
    final String what;
    final ConcurrentLinkedQueue<Object> home;

    Quarantined(ByteBuffer direct, byte[] heap, String what,
        ConcurrentLinkedQueue<Object> home) {
      this.direct = direct;
      this.heap = heap;
      this.what = what;
      this.home = home;
      this.dueMs = Time.monotonicNow() + RECHECK_DELAY_MS;
    }

    @Override
    public long getDelay(TimeUnit unit) {
      return unit.convert(dueMs - Time.monotonicNow(), TimeUnit.MILLISECONDS);
    }

    @Override
    public int compareTo(Delayed o) {
      return Long.compare(dueMs, ((Quarantined) o).dueMs);
    }
  }

  private void installFaults(final Result r, final long seed) {
    final ThreadLocal<Random> rnd =
        ThreadLocal.withInitial(
            () -> new Random(seed ^ Thread.currentThread().getId()));
    DataNodeFaultInjector.set(new DataNodeFaultInjector() {
      @Override
      public void delayReadBlock(String datanodeUuid) {
        Random x = rnd.get();
        double p = x.nextDouble();
        if (p < 0.03) {
          r.slowCreates.incrementAndGet();
          sleepQuietly(100 + x.nextInt(500));
        } else if (p < 0.03 + 0.005 * FAIL_SCALE) {
          r.dnFailures.incrementAndGet();
          throw new RuntimeException("injected failure before read header");
        }
      }

      @Override
      public void delayBlockTransfer(String datanodeUuid) {
        Random x = rnd.get();
        double p = x.nextDouble();
        if (p < 0.06) {
          r.dnStalls.incrementAndGet();
          sleepQuietly(80 + x.nextInt(400));
        } else if (p < 0.07) {
          r.dnLongStalls.incrementAndGet();
          sleepQuietly(1500);
        } else if (p < 0.07 + 0.005 * FAIL_SCALE) {
          r.dnFailures.incrementAndGet();
          throw new RuntimeException("injected failure during transfer");
        }
      }
    });
    DFSClientFaultInjector.set(new DFSClientFaultInjector() {
      @Override
      public void onCreateBlockReader(LocatedBlock block, int chunkIndex,
          long offset, long length) {
        Random x = rnd.get();
        if (x.nextDouble() < 0.02) {
          r.slowCreates.incrementAndGet();
          // Slow to unwind: ignores interrupts, then restores the status.
          long deadline = Time.monotonicNow() + 30 + x.nextInt(250);
          boolean interrupted = false;
          long left;
          while ((left = deadline - Time.monotonicNow()) > 0) {
            try {
              Thread.sleep(left);
            } catch (InterruptedException e) {
              interrupted = true;
            }
          }
          if (interrupted) {
            Thread.currentThread().interrupt();
          }
        }
      }
    });
  }

  private static void sleepQuietly(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private Result run(long thresholdMs, boolean churn) throws Exception {
    final Result r = new Result();
    Configuration clientConf = new Configuration(conf);
    clientConf.setLong(HubSpotStripedReadHedge.THRESHOLD_MILLIS_KEY,
        thresholdMs);
    clientConf.setLong(HubSpotStripedReadHedge.QUIESCE_TIMEOUT_MILLIS_KEY, 20);
    clientConf.setInt(HdfsClientConfigKeys.DFS_CLIENT_SOCKET_TIMEOUT_KEY, 1000);
    if (FAIL_SCALE > 1) {
      clientConf.setLong(HubSpotStripedRefetch.RETRY_WINDOW_BASE_KEY, 0);
    }
    clientConf.setInt(HdfsClientConfigKeys.StripedRead.DATANODE_MAX_ATTEMPTS,
        2);

    final FileSystem client = FileSystem.newInstance(cluster.getURI(0),
        clientConf);
    final DFSClient dfsClient = ((DistributedFileSystem) client).getClient();
    final ThreadPoolExecutor pool = dfsClient.getStripedReadsThreadPool();
    final RejectedExecutionHandler inner =
        pool.getRejectedExecutionHandler();
    pool.setRejectedExecutionHandler((task, executor) -> {
      r.rejections.incrementAndGet();
      inner.rejectedExecution(task, executor);
    });
    final long hedgesBefore = dfsClient.getHedgedReadMetrics()
        .getHedgedReadOps();
    final long winsBefore = dfsClient.getHedgedReadMetrics()
        .getHedgedReadWins();

    installFaults(r, SEED);
    final AtomicBoolean stop = new AtomicBoolean();
    final DelayQueue<Quarantined> quarantine = new DelayQueue<>();
    Thread checker = new Thread(() -> {
      while (!stop.get() || !quarantine.isEmpty()) {
        Quarantined q;
        try {
          q = quarantine.poll(100, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
          return;
        }
        if (q == null) {
          continue;
        }
        int bad = countNonSentinel(q);
        if (bad > 0) {
          r.lateWrites.incrementAndGet();
          r.sample("LATE WRITE " + bad + " bytes into buffer after " + q.what
              + "; " + describeNonSentinel(q));
        }
        q.home.add(q.direct != null ? q.direct : q.heap);
      }
    }, "stress-checker");
    checker.start();

    final long fileLen = expected.length;
    final long groupBytes = 4L * cellSize * ecPolicy.getNumDataUnits();
    final long lastGroupStart = 2 * groupBytes;
    List<Thread> workers = new ArrayList<>();
    final long endAt = Time.monotonicNow() + SECONDS * 1000L;
    for (int t = 0; t < THREADS; t++) {
      final int id = t;
      Thread w = new Thread(() -> {
        Random x = new Random(SEED * 31 + id);
        ConcurrentLinkedQueue<Object> home = new ConcurrentLinkedQueue<>();
        for (int i = 0; i < 3; i++) {
          ByteBuffer d = ByteBuffer.allocateDirect(BUF_CAPACITY);
          fill(d);
          home.add(d);
          byte[] h = new byte[BUF_CAPACITY];
          Arrays.fill(h, SENTINEL);
          home.add(h);
        }
        FSDataInputStream in = null;
        int sinceOpen = 0;
        try {
          while (Time.monotonicNow() < endAt) {
            if (in == null || sinceOpen++ > 150) {
              if (in != null) {
                in.close();
              }
              in = client.open(filePath);
              sinceOpen = 0;
            }
            int len = MIN_READ + x.nextInt(MAX_READ - MIN_READ + 1);
            long off;
            double kind = x.nextDouble();
            if (kind < 0.3) {
              long boundary = (1 + x.nextInt((int) (fileLen / cellSize)))
                  * (long) cellSize;
              off = boundary - 1 - x.nextInt(len - 1);
            } else if (kind < 0.45) {
              off = lastGroupStart + (long) (x.nextDouble()
                  * (fileLen - lastGroupStart));
            } else {
              off = (long) (x.nextDouble() * fileLen);
            }
            off = Math.max(0, Math.min(off, fileLen - 1));
            len = (int) Math.min(len, fileLen - off);
            Object b = home.poll();
            while (b == null) {
              sleepQuietly(5);
              b = home.poll();
            }
            int pad = x.nextInt(64);
            String what = "pread off=" + off + " len=" + len + " pad=" + pad
                + " (" + (b instanceof ByteBuffer ? "direct" : "heap") + ")";
            try {
              if (b instanceof ByteBuffer) {
                ByteBuffer d = (ByteBuffer) b;
                d.clear();
                d.position(pad);
                d.limit(pad + len);
                in.readFully(off, d);
                if (d.position() != pad + len) {
                  r.sample("POSITION " + d.position() + " after " + what);
                  r.wrongReads.incrementAndGet();
                }
                d.clear();
              } else {
                in.readFully(off, (byte[]) b, pad, len);
              }
              r.reads.incrementAndGet();
              r.bytes.addAndGet(len);
              verify(r, b, pad, off, len, what);
            } catch (IOException e) {
              r.failedReads.incrementAndGet();
              r.failureTypes.computeIfAbsent(e.getClass().getSimpleName(),
                  k -> new AtomicLong()).incrementAndGet();
            }
            if (b instanceof ByteBuffer) {
              fill((ByteBuffer) b);
              quarantine.add(new Quarantined((ByteBuffer) b, null, what, home));
            } else {
              Arrays.fill((byte[]) b, SENTINEL);
              quarantine.add(new Quarantined(null, (byte[]) b, what, home));
            }
          }
        } catch (Throwable e) {
          LOG.error("STRESS worker died", e);
          r.sample("WORKER DIED: " + e);
        } finally {
          if (in != null) {
            try {
              in.close();
            } catch (IOException ignored) {
            }
          }
        }
      }, "stress-" + t);
      workers.add(w);
      w.start();
    }

    if (churn) {
      Random x = new Random(SEED);
      while (Time.monotonicNow() < endAt - 20_000) {
        sleepQuietly(25_000);
        int idx = x.nextInt(cluster.getDataNodes().size());
        LOG.info("STRESS churn: stopping DataNode {}", idx);
        MiniDFSCluster.DataNodeProperties dnp = cluster.stopDataNode(idx);
        sleepQuietly(8_000);
        cluster.restartDataNode(dnp, true);
        LOG.info("STRESS churn: restarted DataNode");
      }
    }
    for (Thread w : workers) {
      w.join();
    }
    stop.set(true);
    checker.join();
    client.close();
    pool.setRejectedExecutionHandler(inner);

    LOG.info("STRESS RESULT threshold={}ms churn={} seconds={} threads={} "
            + "seed={} failScale=" + FAIL_SCALE + ": reads={} MB={} "
            + "failedReads={} {} wrongReads={} "
            + "outOfRangeWrites={} lateWrites={} hedges={} wins={} "
            + "rejections={} dnStalls={} dnLongStalls={} dnFailures={} "
            + "slowCreates={}",
        thresholdMs, churn, SECONDS, THREADS, SEED, r.reads,
        r.bytes.get() >> 20, r.failedReads, r.failureTypes, r.wrongReads,
        r.outOfRangeWrites, r.lateWrites,
        dfsClient.getHedgedReadMetrics().getHedgedReadOps() - hedgesBefore,
        dfsClient.getHedgedReadMetrics().getHedgedReadWins() - winsBefore,
        r.rejections, r.dnStalls, r.dnLongStalls, r.dnFailures,
        r.slowCreates);
    return r;
  }

  private static void fill(ByteBuffer d) {
    d.clear();
    while (d.hasRemaining()) {
      d.put(SENTINEL);
    }
    d.clear();
  }

  private static byte at(Object b, int i) {
    return b instanceof ByteBuffer ? ((ByteBuffer) b).get(i) : ((byte[]) b)[i];
  }

  private void verify(Result r, Object b, int pad, long off, int len,
      String what) {
    int firstBad = -1;
    int bad = 0;
    for (int i = 0; i < len; i++) {
      if (at(b, pad + i) != expected[(int) (off + i)]) {
        bad++;
        if (firstBad < 0) {
          firstBad = i;
        }
      }
    }
    if (bad > 0) {
      r.wrongReads.incrementAndGet();
      r.sample("WRONG BYTES " + bad + " of " + len + " in " + what
          + ", first at file offset " + (off + firstBad) + " (cell "
          + (off + firstBad) / cellSize + ", offset in cell "
          + (off + firstBad) % cellSize + "); "
          + sourceOf(b, pad, off, firstBad, len));
    }
    int outside = 0;
    for (int i = 0; i < pad; i++) {
      if (at(b, i) != SENTINEL) {
        outside++;
      }
    }
    for (int i = pad + len; i < BUF_CAPACITY; i++) {
      if (at(b, i) != SENTINEL) {
        outside++;
      }
    }
    if (outside > 0) {
      r.outOfRangeWrites.incrementAndGet();
      r.sample("OUT OF RANGE WRITE " + outside + " bytes in " + what);
    }
  }

  /** Decodes the word at a wrong position back to the file offset it holds. */
  private String sourceOf(Object b, int pad, long off, int firstBad, int len) {
    long filePos = off + firstBad;
    long wordStart = (filePos + 3) & ~3L;
    int idx = (int) (wordStart - off);
    if (idx + 4 > len) {
      return "no full word to decode";
    }
    int word = ((at(b, pad + idx) & 0xff) << 24)
        | ((at(b, pad + idx + 1) & 0xff) << 16)
        | ((at(b, pad + idx + 2) & 0xff) << 8) | (at(b, pad + idx + 3) & 0xff);
    long src = 4L * (word ^ MASK);
    if (src >= 0 && src < expected.length) {
      return "word at file offset " + wordStart + " holds bytes of file offset "
          + src + " (delta " + (src - wordStart) + ", cell " + src / cellSize
          + ")";
    }
    return String.format("word at file offset %d is 0x%08x, not file content",
        wordStart, word);
  }

  private static int countNonSentinel(Quarantined q) {
    int bad = 0;
    for (int i = 0; i < BUF_CAPACITY; i++) {
      byte v = q.direct != null ? q.direct.get(i) : q.heap[i];
      if (v != SENTINEL) {
        bad++;
      }
    }
    return bad;
  }

  private String describeNonSentinel(Quarantined q) {
    for (int i = 0; i + 4 <= BUF_CAPACITY; i++) {
      byte v = q.direct != null ? q.direct.get(i) : q.heap[i];
      if (v != SENTINEL) {
        int a = i & ~3;
        int word = 0;
        for (int k = 0; k < 4; k++) {
          byte c = q.direct != null ? q.direct.get(a + k) : q.heap[a + k];
          word = (word << 8) | (c & 0xff);
        }
        long src = 4L * (word ^ MASK);
        return "first at buffer index " + i + "; word 0x"
            + Integer.toHexString(word)
            + (src >= 0 && src < expected.length
                ? " = file offset " + src : " (not file content)");
      }
    }
    return "";
  }
}
