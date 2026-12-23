package com.picturecreate.doccanvas.service.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 布局基准共用的图数据生成器。
 *
 * 各规模都由节点数确定性生成，边只连接真实存在的节点。
 * 旧基准固定使用 99×100 边集，缩放节点数后会出现悬空边，实际布局图与标注规模不一致。
 */
final class LayoutBenchmarkFixtures {

    /** 与 LargeLogicBoardBenchmarkTest、前端 10k 基准一致的 6 叉 BFS 树 */
    static final int FANOUT = 6;

    private LayoutBenchmarkFixtures() {
    }

    /** 基准图：节点、边、尺寸、层级、生成树与一级分支固定方向 */
    record Fixture(int total, List<String> nodeIds, List<String[]> edges, Map<String, double[]> sizes,
            Map<String, Integer> levels, GraphLayoutService.SpanningTree tree,
            Map<String, String> sideByChild) {
    }

    /**
     * 6 叉 BFS 树：按层序填满节点，父节点下标一定小于子节点下标。
     * 节点宽度 60~140、高度 40~64，模拟真实节点尺寸差异。
     */
    static Fixture bfsTree(int total) {
        if (total < 1) {
            throw new IllegalArgumentException("节点数必须大于 0：" + total);
        }
        List<String> nodeIds = new ArrayList<>(total);
        Map<String, double[]> sizes = new LinkedHashMap<>(total);
        Map<String, Integer> levels = new LinkedHashMap<>(total);
        for (int index = 0; index < total; index++) {
            String id = Integer.toString(index);
            nodeIds.add(id);
            sizes.put(id, new double[] { 60 + (index % 5) * 20, 40 + (index % 3) * 12 });
            levels.put(id, 0);
        }
        List<String[]> edges = new ArrayList<>(Math.max(0, total - 1));
        for (int index = 1; index < total; index++) {
            String parentId = Integer.toString((index - 1) / FANOUT);
            String childId = Integer.toString(index);
            edges.add(new String[] { parentId, childId });
            levels.put(childId, levels.get(parentId) + 1);
        }
        // 一级分支指定左右侧：前 3 个 RIGHT，后 3 个 LEFT
        Map<String, String> sideByChild = new LinkedHashMap<>();
        for (int index = 1; index <= FANOUT && index < total; index++) {
            sideByChild.put(Integer.toString(index), index <= FANOUT / 2 ? "RIGHT" : "LEFT");
        }
        return fixture(total, nodeIds, edges, sizes, levels, sideByChild);
    }

    /**
     * 宽而浅的树：根 -> 约 sqrt(total) 个一级分支 -> 其余叶子，
     * 一级分支数量随规模增长，用来压逻辑图轮廓分段与兄弟堆叠。
     *
     * @param equalWidth true 时全部节点 160×60；false 时宽度错开 70~145，暴露轮廓差异
     */
    static Fixture wideTree(int total, boolean equalWidth) {
        if (total < 3) {
            throw new IllegalArgumentException("宽树至少需要 3 个节点：" + total);
        }
        int branchCount = Math.max(1, (int) Math.round(Math.sqrt((total - 1) * 0.99)));
        int leafCount = total - 1 - branchCount;
        List<String> nodeIds = new ArrayList<>(total);
        Map<String, double[]> sizes = new LinkedHashMap<>(total);
        Map<String, Integer> levels = new LinkedHashMap<>(total);
        for (int index = 0; index < total; index++) {
            String id = Integer.toString(index);
            nodeIds.add(id);
            double[] size = equalWidth
                    ? new double[] { 160, 60 }
                    : new double[] { 70 + ((index + 1) % 6) * 15, 60 };
            sizes.put(id, size);
            levels.put(id, index == 0 ? 0 : (index <= branchCount ? 1 : 2));
        }
        List<String[]> edges = new ArrayList<>(total - 1);
        for (int branch = 1; branch <= branchCount; branch++) {
            edges.add(new String[] { "0", Integer.toString(branch) });
        }
        for (int leaf = 0; leaf < leafCount; leaf++) {
            int leafId = 1 + branchCount + leaf;
            int branchId = 1 + (leaf % branchCount);
            edges.add(new String[] { Integer.toString(branchId), Integer.toString(leafId) });
        }
        // 与旧基准一致：未指定一级分支方向，由算法按两侧高度自动均衡
        return fixture(total, nodeIds, edges, sizes, levels, Map.of());
    }

    /**
     * 在基准图上追加一个新叶子节点，用于增量布局基准。
     * 新节点挂在原图最后一个叶子下，原图对象不被修改。
     */
    static Fixture withExtraLeaf(Fixture base) {
        String parentId = base.nodeIds().get(base.total() - 1);
        String newId = "new-" + base.total();
        List<String> nodeIds = new ArrayList<>(base.nodeIds());
        nodeIds.add(newId);
        Map<String, double[]> sizes = new LinkedHashMap<>(base.sizes());
        sizes.put(newId, new double[] { 120, 52 });
        Map<String, Integer> levels = new LinkedHashMap<>(base.levels());
        levels.put(newId, base.levels().get(parentId) + 1);
        List<String[]> edges = new ArrayList<>(base.edges());
        edges.add(new String[] { parentId, newId });
        Map<String, String> sideByChild = new LinkedHashMap<>(base.sideByChild());
        return fixture(base.total() + 1, nodeIds, edges, sizes, levels, sideByChild);
    }

    private static Fixture fixture(int total, List<String> nodeIds, List<String[]> edges,
            Map<String, double[]> sizes, Map<String, Integer> levels, Map<String, String> sideByChild) {
        GraphLayoutService.SpanningTree tree = GraphLayoutService.spanningTree(nodeIds, edges, levels);
        return new Fixture(total, nodeIds, edges, sizes, levels, tree, sideByChild);
    }
}
