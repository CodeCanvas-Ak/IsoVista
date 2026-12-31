#!/usr/bin/env python3
"""Reproducible interleaved A/B benchmark for PolySI/PolySER MatrixGraph and checker entry points.

Runs baseline and candidate classes inside one JVM through child-first classloaders on the
exact same History objects, alternating start order and saving raw nanosecond samples.

Example (Linux, from repo root):
    python3 scripts/experiments/bench_polysi_matrix.py \
        --base-jar path/to/base-shaded.jar --cand-jar target/DBTest-1.0-SNAPSHOT-shaded.jar \
        --cpu 12 --pairs 12 --warmups 2 --cold-rounds 3 --jvm-xmx 2g --out bench_polysi.json
Pass --workloads DIR to use your own .txt histories instead of the built-in 6 cases.
"""
import argparse
import json
import math
import os
import random
import shutil
import statistics
import subprocess
import tempfile
from pathlib import Path

DRIVER_JAVA = r"""
import checker.Checker;
import checker.IsolationLevel;
import com.google.common.graph.GraphBuilder;
import com.google.common.graph.MutableGraph;
import config.Config;
import history.History;
import util.HistoryLoaderFactory;
import util.Profiler;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class PolySIBench {
    static final class PolyLoader extends URLClassLoader {
        PolyLoader(String jar) throws Exception {
            super(new URL[]{new File(jar).toURI().toURL()}, PolySIBench.class.getClassLoader());
        }
        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("checker.PolySI.")) {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> c = findLoadedClass(name);
                    if (c == null) { try { c = findClass(name); } catch (ClassNotFoundException ignored) {} }
                    if (c != null) { if (resolve) resolveClass(c); return c; }
                }
            }
            return super.loadClass(name, resolve);
        }
    }

    static String esc(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    static String arrNs(List<Long> xs) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < xs.size(); i++) { if (i > 0) sb.append(','); sb.append(xs.get(i)); }
        return sb.append(']').toString();
    }

    static String arrMs(List<Long> xs) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < xs.size(); i++) { if (i > 0) sb.append(','); sb.append(xs.get(i)); }
        return sb.append(']').toString();
    }

    static Object call(Method m, Object target, Object... args) throws Exception {
        try { return m.invoke(target, args); }
        catch (java.lang.reflect.InvocationTargetException e) { throw new RuntimeException(e.getCause()); }
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        PolyLoader lb = new PolyLoader(args[1]), lc = new PolyLoader(args[2]);
        if (mode.equals("matrix")) {
            Path out = Path.of(args[3]);
            int rounds = Integer.parseInt(args[4]);
            Class<?> bc = Class.forName("checker.PolySI.graph.MatrixGraph", true, lb);
            Class<?> cc = Class.forName("checker.PolySI.graph.MatrixGraph", true, lc);
            Constructor<?> bctor = bc.getConstructor(com.google.common.graph.Graph.class);
            Constructor<?> cctor = cc.getConstructor(com.google.common.graph.Graph.class);
            Method bre = bc.getMethod("reachability"), cre = cc.getMethod("reachability");
            Method bco = bc.getMethod("composition", bc), cco = cc.getMethod("composition", cc);

            int[][] shapes = {{200, 6, 1}, {400, 8, 1}, {600, 12, 1}, {400, 10, 0}, {600, 12, 0}, {800, 16, 0}};
            StringBuilder json = new StringBuilder("[");
            boolean firstCase = true;
            for (int[] sh : shapes) {
                for (long seed = 1; seed <= 2; seed++) {
                    int n = sh[0], deg = sh[1]; boolean dag = sh[2] == 1;
                    MutableGraph<Integer> ga = GraphBuilder.directed().allowsSelfLoops(false).build();
                    MutableGraph<Integer> gb = GraphBuilder.directed().allowsSelfLoops(false).build();
                    for (int i = 0; i < n; i++) { ga.addNode(i); gb.addNode(i); }
                    Random rnd = new Random(seed * 7919 + n);
                    int[] perm = new int[n]; for (int i = 0; i < n; i++) perm[i] = i;
                    for (int i = n - 1; i > 0; i--) { int j = rnd.nextInt(i + 1); int t = perm[i]; perm[i] = perm[j]; perm[j] = t; }
                    int[] pos = new int[n]; for (int i = 0; i < n; i++) pos[perm[i]] = i;
                    for (int u = 0; u < n; u++) for (int k = 0; k < deg; k++) {
                        int v = rnd.nextInt(n); if (u == v) continue;
                        if (dag) ga.putEdge(perm[Math.min(pos[u], pos[v])], perm[Math.max(pos[u], pos[v])]); else ga.putEdge(u, v);
                    }
                    for (int u = 0; u < n; u++) for (int k = 0; k < deg; k++) {
                        int v = rnd.nextInt(n); if (u == v) continue;
                        if (dag) gb.putEdge(perm[Math.min(pos[u], pos[v])], perm[Math.max(pos[u], pos[v])]); else gb.putEdge(u, v);
                    }
                    Object b0 = bctor.newInstance(ga), c0 = cctor.newInstance(ga);
                    Object b1 = bctor.newInstance(gb), c1 = cctor.newInstance(gb);
                    for (int w = 0; w < 5; w++) {
                        Object brw = call(bre, bctor.newInstance(ga)), crw = call(cre, cctor.newInstance(ga));
                        if (!brw.toString().equals(crw.toString())) throw new AssertionError("reachability mismatch");
                        Object bcpw = call(bco, b0, b1), ccpw = call(cco, c0, c1);
                        if (!bcpw.toString().equals(ccpw.toString())) throw new AssertionError("composition mismatch");
                    }
                    List<Long> bReach = new ArrayList<>(), cReach = new ArrayList<>();
                    List<Long> bComp = new ArrayList<>(), cComp = new ArrayList<>();
                    List<Long> bPipe = new ArrayList<>(), cPipe = new ArrayList<>();
                    for (int r = 0; r < rounds; r++) {
                        boolean baseFirst = (r % 2 == 0);
                        long[] br, cr, bcNs, ccNs, bp, cpNs;
                        if (baseFirst) {
                            Object brg = bctor.newInstance(ga), crg = cctor.newInstance(ga);
                            long t0 = System.nanoTime(); call(bre, brg); long t1 = System.nanoTime();
                            call(cre, crg); long t2 = System.nanoTime();
                            br = new long[]{t1 - t0}; cr = new long[]{t2 - t1};

                            long c0s = System.nanoTime(); call(bco, b0, b1); long c1s = System.nanoTime();
                            call(cco, c0, c1); long c2s = System.nanoTime();
                            bcNs = new long[]{c1s - c0s}; ccNs = new long[]{c2s - c1s};

                            long p0 = System.nanoTime(); call(bre, bctor.newInstance(ga)); long p1 = System.nanoTime();
                            call(cre, cctor.newInstance(ga)); long p2 = System.nanoTime();
                            bp = new long[]{p1 - p0}; cpNs = new long[]{p2 - p1};
                        } else {
                            Object crg = cctor.newInstance(ga), brg = bctor.newInstance(ga);
                            long t2 = System.nanoTime(); call(cre, crg); long t3 = System.nanoTime();
                            call(bre, brg); long t4 = System.nanoTime();
                            br = new long[]{t4 - t3}; cr = new long[]{t3 - t2};

                            long c2s = System.nanoTime(); call(cco, c0, c1); long c3s = System.nanoTime();
                            call(bco, b0, b1); long c4s = System.nanoTime();
                            bcNs = new long[]{c4s - c3s}; ccNs = new long[]{c3s - c2s};

                            long p2 = System.nanoTime(); call(cre, cctor.newInstance(ga)); long p3 = System.nanoTime();
                            call(bre, bctor.newInstance(ga)); long p4 = System.nanoTime();
                            bp = new long[]{p4 - p3}; cpNs = new long[]{p3 - p2};
                        }
                        bReach.add(br[0]); cReach.add(cr[0]);
                        bComp.add(bcNs[0]); cComp.add(ccNs[0]);
                        bPipe.add(bp[0]); cPipe.add(cpNs[0]);
                    }
                    if (!firstCase) json.append(','); firstCase = false;
                    json.append("{\"case\":").append(esc(String.format("n%d_d%d_%s_s%d", n, deg, dag ? "dag" : "cyc", seed)))
                        .append(",\"n\":").append(n).append(",\"deg\":").append(deg).append(",\"dag\":").append(dag).append(",\"seed\":").append(seed)
                        .append(",\"bReachNs\":").append(arrNs(bReach)).append(",\"cReachNs\":").append(arrNs(cReach))
                        .append(",\"bCompNs\":").append(arrNs(bComp)).append(",\"cCompNs\":").append(arrNs(cComp))
                        .append(",\"bPipeNs\":").append(arrNs(bPipe)).append(",\"cPipeNs\":").append(arrNs(cPipe)).append('}');
                }
            }
            json.append(']');
            Files.write(out, json.toString().getBytes(StandardCharsets.UTF_8));
        } else if (mode.equals("checker")) {
            Path workDir = Path.of(args[3]), out = Path.of(args[4]);
            int warmups = Integer.parseInt(args[5]), rounds = Integer.parseInt(args[6]);
            String model = args[7]; // SI or SER
            Properties props = new Properties();
            props.setProperty(Config.CHECKER_ISOLATION, model.equals("SI") ? IsolationLevel.SNAPSHOT_ISOLATION.name() : IsolationLevel.SERIALIZABLE.name());
            props.setProperty(Config.HISTORY_TYPE, "text");
            Class<?> bc = Class.forName(model.equals("SI") ? "checker.PolySI.PolySI" : "checker.PolySI.PolySER", true, lb);
            Class<?> cc = Class.forName(model.equals("SI") ? "checker.PolySI.PolySI" : "checker.PolySI.PolySER", true, lc);
            Constructor<?> bctor = bc.getConstructor(Properties.class), cctor = cc.getConstructor(Properties.class);

            List<Path> files;
            try (var st = Files.list(workDir)) { files = st.filter(p -> p.toString().endsWith(".txt")).sorted().collect(java.util.stream.Collectors.toList()); }
            StringBuilder json = new StringBuilder("["); boolean firstCase = true;
            String[] tags = {"ENTIRE_EXPERIMENT", "PRUNING", "ONESHOT_ENCODING", "ONESHOT_SOLVE", "SI_SOLVER_GEN_REACHABILITY"};
            for (Path f : files) {
                History<Long, Long> h = (History<Long, Long>) HistoryLoaderFactory.getHistoryLoader("text").loadHistory(f.toString());
                for (int w = 0; w < warmups; w++) {
                    ((Checker) bctor.newInstance(props)).verify(h);
                    ((Checker) cctor.newInstance(props)).verify(h);
                }
                Map<String, List<Long>> bs = new LinkedHashMap<>(), cs = new LinkedHashMap<>();
                for (String t : tags) { bs.put(t, new ArrayList<>()); cs.put(t, new ArrayList<>()); }
                List<Long> bWall = new ArrayList<>(), cWall = new ArrayList<>();
                for (int r = 0; r < rounds; r++) {
                    if (r % 2 == 0) {
                        Profiler.getInstance().clear();
                        long t0 = System.nanoTime(); boolean ba = ((Checker) bctor.newInstance(props)).verify(h); long t1 = System.nanoTime();
                        for (String t : tags) bs.get(t).add(Profiler.getInstance().getTotalTime(t));
                        Profiler.getInstance().clear();
                        long t2 = System.nanoTime(); boolean ca = ((Checker) cctor.newInstance(props)).verify(h); long t3 = System.nanoTime();
                        for (String t : tags) cs.get(t).add(Profiler.getInstance().getTotalTime(t));
                        if (ba != ca) throw new AssertionError("verdict mismatch on " + f + ": " + ba + " vs " + ca);
                        bWall.add(t1 - t0); cWall.add(t3 - t2);
                    } else {
                        Profiler.getInstance().clear();
                        long t2 = System.nanoTime(); boolean ca = ((Checker) cctor.newInstance(props)).verify(h); long t3 = System.nanoTime();
                        for (String t : tags) cs.get(t).add(Profiler.getInstance().getTotalTime(t));
                        Profiler.getInstance().clear();
                        long t0 = System.nanoTime(); boolean ba = ((Checker) bctor.newInstance(props)).verify(h); long t1 = System.nanoTime();
                        for (String t : tags) bs.get(t).add(Profiler.getInstance().getTotalTime(t));
                        if (ba != ca) throw new AssertionError("verdict mismatch on " + f + ": " + ba + " vs " + ca);
                        bWall.add(t1 - t0); cWall.add(t3 - t2);
                    }
                }
                if (!firstCase) json.append(','); firstCase = false;
                json.append("{\"case\":").append(esc(f.getFileName().toString().replace(".txt", ""))).append(",\"model\":").append(esc(model))
                    .append(",\"bWallMs\":").append(arrNs(bWall)).append(",\"cWallMs\":").append(arrNs(cWall));
                for (String t : tags) {
                    json.append(",\"b_").append(t).append("_ms\":").append(arrMs(bs.get(t)))
                        .append(",\"c_").append(t).append("_ms\":").append(arrMs(cs.get(t)));
                }
                json.append('}');
            }
            json.append(']');
            Files.write(out, json.toString().getBytes(StandardCharsets.UTF_8));
        } else if (mode.equals("cold")) {
            // One cold un-warmed verify inside a fresh JVM (History load and JIT warmup excluded/included explicitly).
            String model = args[3];
            History<Long, Long> h = (History<Long, Long>) HistoryLoaderFactory.getHistoryLoader("text").loadHistory(args[4]);
            Properties props = new Properties();
            props.setProperty(Config.CHECKER_ISOLATION, model.equals("SI") ? IsolationLevel.SNAPSHOT_ISOLATION.name() : IsolationLevel.SERIALIZABLE.name());
            props.setProperty(Config.HISTORY_TYPE, "text");
            Class<?> cc = Class.forName(model.equals("SI") ? "checker.PolySI.PolySI" : "checker.PolySI.PolySER", true, lc);
            Constructor<?> ctor = cc.getConstructor(Properties.class);
            Object checkerObj = ctor.newInstance(props);
            Profiler.getInstance().clear();
            long t0 = System.nanoTime();
            boolean acc = ((Checker) checkerObj).verify(h);
            long t1 = System.nanoTime();
            StringBuilder sb = new StringBuilder("{\"accept\":").append(acc).append(",\"wallMs\":").append((t1 - t0) / 1e6);
            for (String tag : new String[]{"PRUNING", "ONESHOT_ENCODING", "ONESHOT_SOLVE", "SI_SOLVER_GEN_REACHABILITY"}) {
                sb.append(",\"").append(tag).append("\":").append(Profiler.getInstance().getTotalTime(tag));
            }
            sb.append('}');
            Files.write(Path.of(args[5]), sb.toString().getBytes(StandardCharsets.UTF_8));
        } else {
            throw new IllegalArgumentException("unknown mode: " + mode);
        }
    }
}
"""


def gen_case(path, sessions, tx_per_session, keys, n_reads, n_writes, read_prob_old=0.9, seed=1, skew=None):
    rng = random.Random(seed)
    next_val = {k: 1 for k in range(1, keys + 1)}
    lines = [f"w({k},0,0,0)" for k in range(1, keys + 1)]
    all_writers = {k: [0] for k in range(1, keys + 1)}
    txn_value = {(0, k): 0 for k in range(1, keys + 1)}
    next_txn = 1
    for s in range(1, sessions + 1):
        for _ in range(tx_per_session):
            t = next_txn
            next_txn += 1
            if skew is not None:
                write_keys = sorted(set([skew] + [k for k in range(1, keys + 1) if k != skew and rng.random() < 0.15]))
            else:
                write_keys = sorted(rng.sample(range(1, keys + 1), min(n_writes, keys)))
            read_candidates = [k for k in range(1, keys + 1) if k not in write_keys]
            read_keys = sorted(rng.sample(read_candidates, min(n_reads, len(read_candidates))))
            for k in read_keys:
                writers = all_writers[k]
                pool = writers[-min(len(writers), max(2, sessions // 2)):] if rng.random() < read_prob_old else writers
                src = rng.choice(pool)
                lines.append(f"r({k},{txn_value[src, k]},{s},{t})")
            for k in write_keys:
                v = next_val[k]
                next_val[k] += 1
                lines.append(f"w({k},{v},{s},{t})")
                txn_value[t, k] = v
                all_writers[k].append(t)
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def default_workloads(out):
    out.mkdir(parents=True, exist_ok=True)
    configs = [
        ("hot_s16_k6_n320", 16, 20, 6, 3, 3, 0.9, 13, None),
        ("hot_s24_k8_n480", 24, 20, 8, 3, 4, 0.9, 14, None),
        ("hot_s32_k8_n640", 32, 20, 8, 3, 3, 0.9, 15, None),
        ("skew_s16_k32_hot0_n320", 16, 20, 32, 2, 2, 0.9, 16, 1),
        ("skew_s32_k64_hot0_n640", 32, 20, 64, 2, 2, 0.9, 17, 1),
        ("mod_s32_k48_n640", 32, 20, 48, 4, 3, 0.85, 20, None),
    ]
    for name, s, tps, k, nr, nw, p, seed, sk in configs:
        gen_case(out / f"{name}.txt", s, tps, k, nr, nw, p, seed, sk)
    return out


def percentile(sorted_vals, p):
    idx = max(0, min(len(sorted_vals) - 1, math.ceil(p * len(sorted_vals)) - 1))
    return sorted_vals[idx]


def ms_stats(samples_ns):
    vals = sorted(v / 1e6 for v in samples_ns)
    return {"median": round(statistics.median(vals), 6), "p95": round(percentile(vals, 0.95), 6)}


def ms_stats_raw(samples_ms):
    vals = sorted(samples_ms)
    return {"median": round(statistics.median(vals), 6), "p95": round(percentile(vals, 0.95), 6)}


def summarize_matrix(rows):
    out = []
    for r in rows:
        item = {k: r[k] for k in ("case", "n", "deg", "dag", "seed")}
        for metric, label in (("Reach", "reachability"), ("Comp", "composition"), ("Pipe", "construct_plus_reach")):
            b = ms_stats(r["b" + metric + "Ns"])
            c = ms_stats(r["c" + metric + "Ns"])
            item[label] = {"base_median_ms": b["median"], "cand_median_ms": c["median"],
                           "base_p95_ms": b["p95"], "cand_p95_ms": c["p95"],
                           "speedup_median": round(b["median"] / max(c["median"], 1e-9), 2),
                           "speedup_p95": round(b["p95"] / max(c["p95"], 1e-9), 2)}
        out.append(item)
    return out


def summarize_checker(rows, tags):
    out = []
    for r in rows:
        item = {"case": r["case"], "model": r["model"]}
        b = ms_stats(r["bWallMs"])
        c = ms_stats(r["cWallMs"])
        item["verify_wall"] = {"base_median_ms": b["median"], "cand_median_ms": c["median"],
                               "base_p95_ms": b["p95"], "cand_p95_ms": c["p95"],
                               "speedup_median": round(b["median"] / max(c["median"], 1e-9), 3)}
        for t in tags:
            b = ms_stats_raw(r[f"b_{t}_ms"])
            c = ms_stats_raw(r[f"c_{t}_ms"])
            item[t] = {"base_median_ms": b["median"], "cand_median_ms": c["median"],
                       "speedup_median": round(b["median"] / max(c["median"], 1e-9), 3) if c["median"] > 0 else None}
        out.append(item)
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base-jar", required=True)
    ap.add_argument("--cand-jar", required=True)
    ap.add_argument("--workloads", type=Path, default=None, help="Directory of .txt register histories (default: built-in 6 cases)")
    ap.add_argument("--out", type=Path, default=Path("bench_polysi_results.json"))
    ap.add_argument("--pairs", type=int, default=15, help="Measured interleaved pairs per case after warmup")
    ap.add_argument("--warmups", type=int, default=3, help="Warmup pairs per checker workload")
    ap.add_argument("--cpu", type=int, default=None, help="Pin benchmark Java process to this CPU id via taskset")
    ap.add_argument("--models", default="SI,SER")
    ap.add_argument("--skip-matrix", action="store_true")
    ap.add_argument("--cold-rounds", type=int, default=0, help="Fresh-JVM un-warmed rounds per workload (alternating base/cand processes)")
    ap.add_argument("--jvm-xms", default="512m", help="JVM initial heap size for benchmark Java processes")
    ap.add_argument("--jvm-xmx", default="2g", help="JVM max heap size for benchmark Java processes")
    args = ap.parse_args()

    base_jar = str(Path(args.base_jar).resolve())
    cand_jar = str(Path(args.cand_jar).resolve())
    java = shutil.which("java") or "java"
    javac = shutil.which("javac") or "javac"
    taskset = shutil.which("taskset")
    prefix = [taskset, "-c", str(args.cpu)] if (args.cpu is not None and taskset) else []

    tags = ["ENTIRE_EXPERIMENT", "PRUNING", "ONESHOT_ENCODING", "ONESHOT_SOLVE", "SI_SOLVER_GEN_REACHABILITY"]
    result = {"config": {"base_jar": base_jar, "cand_jar": cand_jar, "pairs": args.pairs, "warmups": args.warmups,
                         "cpu": args.cpu if prefix else None, "java": java}}

    with tempfile.TemporaryDirectory(prefix="polysi-bench-") as tmp:
        tmp = Path(tmp)
        src = tmp / "PolySIBench.java"
        src.write_text(DRIVER_JAVA, encoding="utf-8")
        subprocess.run([javac, "-encoding", "UTF-8", "-cp", base_jar, "-d", str(tmp), str(src)], check=True)
        cp = f"{tmp}{os.pathsep}{base_jar}"

        if not args.skip_matrix:
            mout = tmp / "matrix.json"
            subprocess.run(prefix + [java, f"-Xms{args.jvm_xms}", f"-Xmx{args.jvm_xmx}", "--enable-native-access=ALL-UNNAMED", "-cp", cp, "PolySIBench", "matrix", base_jar, cand_jar, str(mout), str(args.pairs)], check=True)
            result["matrix_summary"] = summarize_matrix(json.loads(mout.read_text()))
            result["matrix_raw"] = json.loads(mout.read_text())

        work = Path(args.workloads).resolve() if args.workloads else default_workloads(tmp / "workloads")
        result["checker_summary"] = {}
        result["checker_raw"] = {}
        for model in [m.strip() for m in args.models.split(",") if m.strip()]:
            cout = tmp / f"checker_{model}.json"
            subprocess.run(prefix + [java, f"-Xms{args.jvm_xms}", f"-Xmx{args.jvm_xmx}", "--enable-native-access=ALL-UNNAMED", "-cp", cp, "PolySIBench", "checker", base_jar, cand_jar, str(work), str(cout), str(args.warmups), str(args.pairs), model], check=True)
            raw = json.loads(cout.read_text())
            result["checker_raw"][model] = raw
            result["checker_summary"][model] = summarize_checker(raw, tags)

        if args.cold_rounds > 0:
            result["cold_summary"] = {}
            result["cold_raw"] = {}
            files = sorted(Path(work).glob("*.txt"))
            for model in [m.strip() for m in args.models.split(",") if m.strip()]:
                model_rows = []
                for f in files:
                    b_times, c_times = [], []
                    for r in range(args.cold_rounds):
                        for is_base in ((True, False) if r % 2 == 0 else (False, True)):
                            jar = base_jar if is_base else cand_jar
                            out_json = tmp / f"cold_{model}_{f.stem}_{r}_{'b' if is_base else 'c'}.json"
                            # Isolate classes for this run via dedicated classloader URL: PolyLoader uses candJar for lc;
                            # for cold process pass same jar as candJar position so lc loads that jar's PolySI classes.
                            cmd = prefix + [java, f"-Xms{args.jvm_xms}", f"-Xmx{args.jvm_xmx}", "--enable-native-access=ALL-UNNAMED", "-cp", f"{tmp}{os.pathsep}{jar}", "PolySIBench", "cold", jar, jar, model, str(f), str(out_json)]
                            subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                            d = json.loads(out_json.read_text())
                            if is_base:
                                b_times.append(d["wallMs"])
                                b_acc = d["accept"]
                            else:
                                c_times.append(d["wallMs"])
                                c_acc = d["accept"]
                    if b_acc != c_acc:
                        raise AssertionError(f"cold verdict mismatch on {f}")
                    bm, cm = round(statistics.median(b_times), 3), round(statistics.median(c_times), 3)
                    model_rows.append({"case": f.stem, "model": model, "base_median_ms": bm, "cand_median_ms": cm,
                                       "speedup_median": round(bm / max(cm, 1e-9), 3)})
                    result["cold_raw"].setdefault(model, {})[f.stem] = {"base_ms": b_times, "cand_ms": c_times}
                result["cold_summary"][model] = model_rows

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(result, indent=2, ensure_ascii=False), encoding="utf-8")

    for section, label in (("reachability", "MatrixGraph.reachability"), ("composition", "MatrixGraph.composition"), ("construct_plus_reach", "MatrixGraph 构造+闭包")):
        vals = [s[section]["speedup_median"] for s in result.get("matrix_summary", [])]
        if vals:
            print(f"{label}: min={min(vals):.2f}x median={statistics.median(vals):.2f}x max={max(vals):.2f}x")
    for model, rows in result["checker_summary"].items():
        sp = [r["verify_wall"]["speedup_median"] for r in rows]
        print(f"{model} verify wall: min={min(sp):.2f}x median={statistics.median(sp):.2f}x max={max(sp):.2f}x")
        reach = [r["SI_SOLVER_GEN_REACHABILITY"]["speedup_median"] for r in rows if r["SI_SOLVER_GEN_REACHABILITY"]["speedup_median"]]
        if reach:
            print(f"{model} SI_SOLVER_GEN_REACHABILITY: min={min(reach):.2f}x median={statistics.median(reach):.2f}x max={max(reach):.2f}x")
    for model, rows in result.get("cold_summary", {}).items():
        sp = [r["speedup_median"] for r in rows]
        print(f"{model} COLD fresh-JVM verify wall: min={min(sp):.2f}x median={statistics.median(sp):.2f}x max={max(sp):.2f}x")
    print(f"Saved JSON (including raw samples) to {args.out}")


if __name__ == "__main__":
    main()
