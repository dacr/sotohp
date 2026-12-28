// A grid of tiles of the same size, only the ones in sight are in the page : lists of thousands stay light on a phone.
import { useEffect, useMemo, useRef, type ReactNode, type RefObject } from "react";
import { onReveal } from "../viewer/source";
import { useKeptPlace, useMeasure, useViewport } from "./hooks";

interface VirtualGridProps {
  /** the id of the list given to the viewer, to bring back in sight the item it last showed */
  id?: string;
  count: number;
  /** the narrowest a tile gets, and the least tiles in a row */
  minWidth?: number;
  minColumns?: number;
  /** or the tiles in a row for a width */
  columns?: (width: number) => number;
  gap?: number;
  /** the height of a tile for its width, square by default */
  height?: (width: number) => number;
  children: (index: number, style: { position: "absolute"; left: number; top: number; width: number; height: number }) => ReactNode;
  containerRef?: RefObject<HTMLDivElement | null>;
  className?: string;
}

export function VirtualGrid({ id, count, minWidth = 160, minColumns = 1, columns: columnsFor, gap = 2, height, children, containerRef, className }: VirtualGridProps) {
  const own = useRef<HTMLDivElement>(null);
  const container = containerRef ?? own;
  const { width, top } = useMeasure(container);
  const view = useViewport();

  const columns = columnsFor ? columnsFor(width) : Math.max(minColumns, Math.floor((width + gap) / (minWidth + gap)));
  const tile = Math.max(1, (width - gap * (columns - 1)) / columns);
  const row = (height ? height(tile) : tile) + gap;
  const total = Math.ceil(count / columns) * row;
  // renewed with its sizes only, not with the functions given : a new grid puts the page back at its place
  const grid = useMemo(() => ({ columns, tile, row, total }), [columns, tile, row, total]);

  useKeptPlace(
    grid,
    view,
    (y) => (count > 0 && y > top ? Math.min(count - 1, Math.floor((y - top) / grid.row) * grid.columns) : null),
    (item) => top + Math.floor(Math.min(count - 1, item) / grid.columns) * grid.row
  );

  useEffect(() => {
    if (!id) return;
    return onReveal((list, index) => {
      if (list !== id) return;
      const y = top + Math.floor(index / grid.columns) * grid.row;
      if (y < window.scrollY + 60 || y + grid.row > window.scrollY + window.innerHeight - 80) window.scrollTo(0, y - (window.innerHeight - grid.row) / 2);
    });
  }, [id, grid, top]);

  const items: ReactNode[] = [];
  if (width > 0) {
    const first = Math.max(0, Math.floor((view.top - top - view.height * 0.7) / grid.row)) * grid.columns;
    const last = Math.min(count, (Math.ceil((view.top - top + view.height * 1.7) / grid.row) + 1) * grid.columns);
    for (let index = first; index < last; index++)
      items.push(
        children(index, {
          position: "absolute",
          left: (index % grid.columns) * (grid.tile + gap),
          top: Math.floor(index / grid.columns) * grid.row,
          width: grid.tile,
          height: grid.row - gap,
        })
      );
  }
  return (
    <div ref={container} className={`virtual-grid ${className ?? ""}`} style={{ height: grid.total }}>
      {items}
    </div>
  );
}
