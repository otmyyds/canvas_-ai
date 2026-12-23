package com.picturecreate.doccanvas.service.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 纯内存算法基准：不连数据库、不起 Spring 上下文，只测布局算法本体。
 *
 * 覆盖 500 / 1000 / 5000 / 10000 节点，对照三部分：
 * 1. 逻辑图全量布局（TidyLogicLayout.layout）；
 * 2. 生成树 / 算法本体 / 全链路拆解；
 * 3. 新增一个叶子节点时的增量布局（TidyLogicLayout.layoutIncremental）。
 */
@DisplayName("多规模布局算法拆解与增量基准")
class AlgorithmBenchmarkTest {

    private static final int[] SIZES = { 500, 1_000, 5_000, 10_000 };
    private static final int ROUNDS = 5;
    private static final int WARMUP_ROUNDS = 2;

    @Test
    @DisplayName("逻辑图全量布局算法本体耗时")
    void benchmarkLayoutOnly() {
        for (int total : SIZES) {
            LayoutBenchmarkFixtures.Fixture fixture = LayoutBenchmarkFixtures.bfsTree(total);
            for (int round = 0; round < WARMUP_ROUNDS; round++) {
                TidyLogicLayout.layout(fixture.nodeIds(), fixture.tree(), fixture.sizes(),
                        fixture.sideByChild());
            }

            long[] times = new long[ROUNDS];
            for (int round = 0; round < ROUNDS; round++) {
                long start = System.nanoTime();
                Map<String, double[]> positions =
                        TidyLogicLayout.layout(fixture.nodeIds(), fixture.tree(), fixture.sizes(),
                                fixture.sideByChild());
                times[round] = (System.nanoTime() - start) / 1_000_000L;
                assertThat(positions).hasSize(total);
                assertFinite(positions);
            }
            long[] sorted = times.clone();
            Arrays.sort(sorted);
            System.out.printf("[算法本体 TidyLogicLayout %5d 节点] 中位=%4d ms，5 次=%s%n",
                    total, sorted[ROUNDS / 2], Arrays.toString(times));
        }
    }

    /** 把 layoutLogicChart 拆成 spanningTree / 算法本体 / 全链路三段计时 */
    @Test
    @DisplayName("生成树、布局本体与全链路耗时拆解")
    void benchmarkPipelineBreakdown() {
        for (int total : SIZES) {
            for (boolean equalWidth : new boolean[] { true, false }) {
                LayoutBenchmarkFixtures.Fixture fixture = LayoutBenchmarkFixtures.wideTree(total, equalWidth);
                for (int round = 0; round < WARMUP_ROUNDS; round++) {
                    GraphLayoutService.layoutLogicChart(fixture.nodeIds(), fixture.edges(),
                            fixture.sizes(), fixture.levels());
                }

                long spanning = median(() -> GraphLayoutService.spanningTree(
                        fixture.nodeIds(), fixture.edges(), fixture.levels()));
                long layoutOnly = median(() -> TidyLogicLayout.layout(
                        fixture.nodeIds(), fixture.tree(), fixture.sizes(), Map.of()));
                long full = median(() -> GraphLayoutService.layoutLogicChart(
                        fixture.nodeIds(), fixture.edges(), fixture.sizes(), fixture.levels(),
                        Map.of()));
                Map<String, double[]> positions = GraphLayoutService.layoutLogicChart(
                        fixture.nodeIds(), fixture.edges(), fixture.sizes(), fixture.levels(),
                        Map.of());
                assertThat(positions).hasSize(total);
                assertFinite(positions);

                System.out.printf("[拆解 %5d 节点 %s] spanningTree=%d ms，layout=%d ms，全链路=%d ms%n",
                        total, equalWidth ? "等宽 160×60" : "宽度错开 70~145", spanning, layoutOnly, full);
            }
        }
    }

    @Test
    @DisplayName("新增一个叶子的增量布局耗时")
    void benchmarkIncremental() {
        for (int total : SIZES) {
            LayoutBenchmarkFixtures.Fixture base = LayoutBenchmarkFixtures.bfsTree(total);
            // 先对原图做一次局部布局，拿到与当前结构一致的缓存状态
            TidyLogicLayout.IncrementalResult baseResult = TidyLogicLayout.layoutIncremental(
                    base.nodeIds(), base.tree(), base.sizes(), base.sideByChild(), null);
            assertThat(baseResult.positions()).hasSize(total);

            LayoutBenchmarkFixtures.Fixture updated = LayoutBenchmarkFixtures.withExtraLeaf(base);
            for (int round = 0; round < WARMUP_ROUNDS; round++) {
                incremental(updated, baseResult.state());
            }

            long[] times = new long[ROUNDS];
            for (int round = 0; round < ROUNDS; round++) {
                long start = System.nanoTime();
                TidyLogicLayout.IncrementalResult result = incremental(updated, baseResult.state());
                times[round] = (System.nanoTime() - start) / 1_000_000L;
                assertThat(result.positions()).hasSize(total + 1);
                assertFinite(result.positions());
            }
            long[] sorted = times.clone();
            Arrays.sort(sorted);
            System.out.printf("[增量布局 +1 叶子 %5d→%d 节点] 中位=%4d ms，5 次=%s%n",
                    total, total + 1, sorted[ROUNDS / 2], Arrays.toString(times));
        }
    }

    /** 冷态首轮：不预热，直接测第一次调用，用来对照冷启动耗时 */
    @Test
    @DisplayName("冷态首轮 10000 节点全链路耗时")
    void coldFirstCall() {
        LayoutBenchmarkFixtures.Fixture fixture = LayoutBenchmarkFixtures.bfsTree(10_000);
        long start = System.nanoTime();
        Map<String, double[]> positions = GraphLayoutService.layoutLogicChart(
                fixture.nodeIds(), fixture.edges(), fixture.sizes(), fixture.levels(), fixture.sideByChild());
        long ms = (System.nanoTime() - start) / 1_000_000L;
        assertThat(positions).hasSize(10_000);
        assertFinite(positions);
        System.out.printf("[冷态首轮 10000 节点] %d ms（未预热）%n", ms);
    }

    private static TidyLogicLayout.IncrementalResult incremental(LayoutBenchmarkFixtures.Fixture fixture,
            TidyLogicLayout.LayoutState previous) {
        return TidyLogicLayout.layoutIncremental(fixture.nodeIds(), fixture.tree(), fixture.sizes(),
                fixture.sideByChild(), previous);
    }

    private static long median(Supplier<?> action) {
        long[] samples = new long[3];
        for (int i = 0; i < samples.length; i++) {
            long start = System.nanoTime();
            action.get();
            samples[i] = (System.nanoTime() - start) / 1_000_000L;
        }
        Arrays.sort(samples);
        return samples[1];
    }

    private static void assertFinite(Map<String, double[]> positions) {
        assertThat(positions.values()).allSatisfy(point -> {
            assertThat(Double.isFinite(point[0])).isTrue();
            assertThat(Double.isFinite(point[1])).isTrue();
        });
    }
}
