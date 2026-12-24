/** 贝塞尔控制点水平偏移，对齐 Freeplane 的 XCTRL / CHILD_XCTRL */
export const EDGE_PARENT_CTRL = 12;
export const EDGE_CHILD_CTRL = 20;

export type LogicEdgeBounds = {
  minX: number;
  minY: number;
  maxX: number;
  maxY: number;
  center: { x: number; y: number };
};

export type LogicEdgeProps = {
  startX: number;
  startY: number;
  cp1X: number;
  cp1Y: number;
  cp2X: number;
  cp2Y: number;
  endX: number;
  endY: number;
};

export type LogicEdgeGeometry = {
  x: number;
  y: number;
  props: LogicEdgeProps;
  /** 父子节点矩形真实相交（拖宽后尚未整理）：连线收为零长度，不反折拉长 */
  collapsed: boolean;
};

const ZERO_PROPS: LogicEdgeProps = {
  startX: 0,
  startY: 0,
  cp1X: 0,
  cp1Y: 0,
  cp2X: 0,
  cp2Y: 0,
  endX: 0,
  endY: 0
};

/** 退化连线没有可绘制长度（拖宽导致节点重叠时使用） */
export function isCollapsedLogicEdge(props: LogicEdgeProps): boolean {
  return Math.abs(props.endX - props.startX) < 0.01 && Math.abs(props.endY - props.startY) < 0.01;
}

/**
 * 按父子节点的包围盒计算逻辑图贝塞尔连线。
 * 逻辑图始终左右展开：子节点在右侧就用父右中点连子左中点，否则镜像。
 * 节点因手动拉宽暂时盖住父/子节点（矩形相交）时，端点不再越过起点反折，而是把连线收为零长度；
 * 仅水平越界但上下分离时节点并未重叠，保留连接曲线。
 */
export function computeLogicEdgeGeometry(
  parentBounds: LogicEdgeBounds,
  childBounds: LogicEdgeBounds
): LogicEdgeGeometry {
  const dir = childBounds.center.x >= parentBounds.center.x ? 1 : -1;
  const start = {
    x: dir > 0 ? parentBounds.maxX : parentBounds.minX,
    y: parentBounds.center.y
  };
  let end = {
    x: dir > 0 ? childBounds.minX : childBounds.maxX,
    y: childBounds.center.y
  };
  const gap = dir > 0 ? end.x - start.x : start.x - end.x;
  const verticalOverlap = Math.min(parentBounds.maxY, childBounds.maxY)
    - Math.max(parentBounds.minY, childBounds.minY);
  if (gap <= 0.01) {
    if (verticalOverlap > 0.01) {
      // 两个矩形真实相交时才收起连线，避免曲线反折穿进节点内部
      return { x: start.x, y: start.y, props: { ...ZERO_PROPS }, collapsed: true };
    }
    // 仅水平越界但上下完全分离（如父节点拉宽到上方兄弟子树下方）：节点并未重叠，控制点退回端点保留连接
    const minX = Math.min(start.x, end.x);
    const minY = Math.min(start.y, end.y);
    return {
      x: minX,
      y: minY,
      collapsed: false,
      props: {
        startX: start.x - minX,
        startY: start.y - minY,
        cp1X: start.x - minX,
        cp1Y: start.y - minY,
        cp2X: end.x - minX,
        cp2Y: end.y - minY,
        endX: end.x - minX,
        endY: end.y - minY
      }
    };
  }
  end = { x: end.x, y: end.y };
  // 节点拉宽后父子间距会缩小；控制点不能越过对方，否则曲线会反折、包围盒变长（看起来像线被拉出去）
  const halfGap = gap / 2;
  const cp1 = { x: start.x + dir * Math.min(EDGE_PARENT_CTRL, halfGap), y: start.y };
  const cp2 = { x: end.x - dir * Math.min(EDGE_CHILD_CTRL, halfGap), y: end.y };

  const minX = Math.min(start.x, end.x, cp1.x, cp2.x);
  const minY = Math.min(start.y, end.y, cp1.y, cp2.y);
  return {
    x: minX,
    y: minY,
    collapsed: false,
    props: {
      startX: start.x - minX,
      startY: start.y - minY,
      cp1X: cp1.x - minX,
      cp1Y: cp1.y - minY,
      cp2X: cp2.x - minX,
      cp2Y: cp2.y - minY,
      endX: end.x - minX,
      endY: end.y - minY
    }
  };
}