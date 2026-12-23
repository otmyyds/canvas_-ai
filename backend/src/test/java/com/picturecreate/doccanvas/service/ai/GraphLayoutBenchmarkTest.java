package com.picturecreate.doccanvas.service.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 多规模逻辑图全量布局基准（纯内存，不连数据库、不起 Spring 上下文）。
 *
 * 测「生成树 + TidyLogicLayout 全量布局」完整链路，覆盖 500 / 1000 / 5000 / 10000 节点。
 * 同时覆盖宽而浅（压轮廓分段）和 6 叉 BFS（与数据库基准同结构）两类图。
 */
@DisplayName("多规模逻辑图全量布局基准")
class GraphLayoutBenchmarkTest {

    private static final int[] SIZES = { 500, 1_000, 5_000, 10_000 };
    private static final int WARMUP_ROUNDS = 2;
    private static final int MEASURED_ROUNDS = 5;

    @Test
    @DisplayName("500/1000/5000/10000 节点逻辑图全量布局耗时")
    void benchmarkFullLayout() {
        for (int total : SIZES) {
            Map<String, LayoutBenchmarkFixtures.Fixture> shapes = new LinkedHashMap<>();
            shapes.put("宽树等宽", LayoutBenchmarkFixtures.wideTree(total, true));
            shapes.put("宽树错宽", LayoutBenchmarkFixtures.wideTree(total, false));
            shapes.put("6叉BFS", LayoutBenchmarkFixtures.bfsTree(total));
            for (Map.Entry<String, LayoutBenchmarkFixtures.Fixture> entry : shapes.entrySet()) {
                runCase(total, entry.getKey(), entry.getValue());
            }
        }
    }

    private void runCase(int total, String shapeName, LayoutBenchmarkFixtures.Fixture fixture) {
        // 先跑两轮让类加载与 JIT 稳定，再记录真实耗时
        for (int round = 0; round < WARMUP_ROUNDS; round++) {
            layout(fixture);
        }

        long[] costs = new long[MEASURED_ROUNDS];
        Map<String, double[]> positions = Map.of();
        for (int round = 0; round < MEASURED_ROUNDS; round++) {
            long start = System.nanoTime();
            positions = layout(fixture);
            costs[round] = (System.nanoTime() - start) / 1_000_000L;
        }

        assertThat(positions).hasSize(total);
        assertThat(positions.values()).allSatisfy(point -> {
            assertThat(Double.isFinite(point[0])).isTrue();
            assertThat(Double.isFinite(point[1])).isTrue();
        });

        long[] sorted = costs.clone();
        Arrays.sort(sorted);
        System.out.printf("[全量布局 %9s 节点=%5d] 中位=%4d ms，5 次=%s%n",
                shapeName, total, sorted[MEASURED_ROUNDS / 2], Arrays.toString(costs));
    }

    private static Map<String, double[]> layout(LayoutBenchmarkFixtures.Fixture fixture) {
        return GraphLayoutService.layoutLogicChart(
                fixture.nodeIds(), fixture.edges(), fixture.sizes(), fixture.levels());
    }
}
