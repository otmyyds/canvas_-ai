package com.picturecreate.doccanvas.service.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 逻辑图 fork 节点手动尺寸约束测试：
 * 宽度下限放开到 FORK_MIN_W 让文字按宽度折行；上限为单行文字宽 + 每边 16px 留白（不设固定 360 上限）；硬换行规则不变。
 */
@DisplayName("节点尺寸估算：逻辑图 fork 节点手动尺寸")
class NodeSizeEstimatorTest {

    /** 15 位数字，单行约 212px：默认宽约 228，拖窄后按宽度折行 */
    private static final String DIGITS = "123456789101234";

    @Test
    @DisplayName("缩窄宽度：允许拖到单行文字宽以内，高度按新宽度折行增加")
    void narrowWidthWrapsTextAndGrowsHeight() {
        NodeSizeEstimator.NodeSize wide = NodeSizeEstimator.clampFork(DIGITS, 228, 10);
        NodeSizeEstimator.NodeSize narrow = NodeSizeEstimator.clampFork(DIGITS, 140, 10);

        assertThat(narrow.width()).isEqualTo(140);
        assertThat(wide.height()).isCloseTo(45.7, within(1e-6)); // 单行：29.7 + 16
        assertThat(narrow.height()).isCloseTo(75.4, within(1e-6)); // 两行：2 * 29.7 + 16
    }

    @Test
    @DisplayName("宽度下限：最多缩到 FORK_MIN_W=40，不能无限缩窄")
    void widthStopsAtMinimum() {
        NodeSizeEstimator.NodeSize size = NodeSizeEstimator.clampFork(DIGITS, 10, 46);
        assertThat(size.width()).isEqualTo(40);
        assertThat(size.height()).isGreaterThan(75.4);
    }

    @Test
    @DisplayName("文字少：宽度上限为单行文字宽 + 每边 16px 留白，拖宽也贴近文字")
    void widthStopsAtSingleLinePlusMaxPadding() {
        NodeSizeEstimator.NodeSize singleLine = NodeSizeEstimator.estimateFork(DIGITS);
        NodeSizeEstimator.NodeSize widened = NodeSizeEstimator.clampFork(DIGITS, 999, 46);
        assertThat(widened.width()).isCloseTo(singleLine.width() + 16, within(1e-6));
        // 拉宽后文字回到单行，高度落在单行区间
        assertThat(widened.height()).isCloseTo(46, within(1e-6));
    }

    @Test
    @DisplayName("文字多：宽度上限随单行文字宽增长，不再被固定 360 截断")
    void longTextWidthLimitGrowsWithText() {
        String longDigits = DIGITS + DIGITS;
        NodeSizeEstimator.NodeSize widened = NodeSizeEstimator.clampFork(longDigits, 9999, 46);
        assertThat(widened.width()).isGreaterThan(360);
        assertThat(widened.width()).isLessThan(9999);
        assertThat(widened.height()).isCloseTo(46, within(1e-6));
    }

    @Test
    @DisplayName("手动拖拽：贴边宽度下不按后端估算把高度多撑一行")
    void manualForkTrustsFrontendHeightAtTightWidth() {
        // 31 位数字浏览器实测单行约 425px，贴边宽约 457px；后端按字符求和约 443px，会误判为两行
        String longDigits = "1234567891012345678910123456789";
        NodeSizeEstimator.NodeSize manual = NodeSizeEstimator.clampManualFork(longDigits, 457.15, 62);
        assertThat(manual.width()).isEqualTo(457.15);
        assertThat(manual.height()).isEqualTo(62);
        // 普通 clampFork（AI 改标题等无浏览器测量值场景）仍按估算补足高度，不受影响
        NodeSizeEstimator.NodeSize estimated = NodeSizeEstimator.clampFork(longDigits, 457.15, 62);
        assertThat(estimated.height()).isGreaterThan(74);
    }

    @Test
    @DisplayName("手动拖拽：超大高度与非有限尺寸被夹回合法范围")
    void manualForkClampsOversizedHeightAndRejectsInvalidNumbers() {
        NodeSizeEstimator.NodeSize huge = NodeSizeEstimator.clampManualFork(DIGITS, 140, 100000);
        assertThat(huge.width()).isEqualTo(140);
        // 两行估算多留一行余量：3 * 29.7 + 32
        assertThat(huge.height()).isCloseTo(3 * 29.7 + 32, within(1e-6));

        NodeSizeEstimator.NodeSize invalid = NodeSizeEstimator.clampManualFork(
                DIGITS, Double.NaN, Double.POSITIVE_INFINITY);
        assertThat(invalid.width()).isEqualTo(40);
        assertThat(invalid.height()).isEqualTo(30);
    }

    @Test
    @DisplayName("手动拖拽：宽度超出文字上限时截断宽度并补足最低高度")
    void manualForkClampsOversizedWidthAndHeight() {
        NodeSizeEstimator.NodeSize size = NodeSizeEstimator.clampManualFork(DIGITS, 9999, 10);
        assertThat(size.width()).isCloseTo(NodeSizeEstimator.clampFork(DIGITS, 9999, 46).width(), within(1e-6));
        assertThat(size.height()).isCloseTo(NodeSizeEstimator.estimateFork(DIGITS).height(), within(1e-6));
    }

    @Test
    @DisplayName("高度跟随宽度：拖窄夹到折行高度，行数变少后可以收回")
    void heightFollowsWrappedRows() {
        NodeSizeEstimator.NodeSize narrowTall = NodeSizeEstimator.clampFork(DIGITS, 140, 999);
        NodeSizeEstimator.NodeSize wideShort = NodeSizeEstimator.clampFork(DIGITS, 240, 999);
        assertThat(narrowTall.height()).isCloseTo(91.4, within(1e-6)); // 两行 + 最大 16px 留白
        assertThat(wideShort.height()).isCloseTo(61.7, within(1e-6)); // 单行 + 最大 16px 留白
    }

    @Test
    @DisplayName("硬换行不变：标题里的 \\n 仍然强制换行，缩窄只会继续多折行")
    void hardNewlineStillBreaksLine() {
        NodeSizeEstimator.NodeSize size = NodeSizeEstimator.clampFork("12345678910\n1234", 140, 46);
        assertThat(size.width()).isEqualTo(140);
        // 第一段 11 位折成两行（8 + 3），第二段独立占一行 -> 共 3 行
        assertThat(size.height()).isCloseTo(105.1, within(1e-6)); // 3 * 29.7 + 16
    }
}