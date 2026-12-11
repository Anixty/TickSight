export type TableColumn = 'name' | 'time' | 'averageTime' | 'tickSource' | 'position' | 'chunk';

export type TableSort = {
  column: TableColumn;
  direction: 'ascending' | 'descending';
};

export const defaultTableSort: TableSort = { column: 'time', direction: 'descending' };
export const compareNames = new Intl.Collator(undefined, { numeric: true }).compare;

type Position = { x: number; y?: number; z: number };

export function comparePositions(a: Position, b: Position) {
  return a.x - b.x || (a.y ?? 0) - (b.y ?? 0) || a.z - b.z;
}

export function sortRows<T>(rows: readonly T[], direction: TableSort['direction'], compare: (a: T, b: T) => number) {
  return [...rows].sort(direction === 'ascending' ? compare : (a, b) => compare(b, a));
}
