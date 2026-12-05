// Bounded catalog pagination (robot-service GET /robots/ and
// GET /robots/<id>/versions): each response is at most
// CATALOG_PAGE_LIMIT rows, so callers that need the whole list
// (new-ladder robot picker, robot names, version history) page
// through explicitly instead of silently seeing only page one.

export const CATALOG_PAGE_LIMIT = 200;

/** Server batch bound for ?ids= / comma-id reads. */
export const CATALOG_BATCH_LIMIT = 200;

// Runaway guard: 500 pages x 200 rows = 100k rows, far above any
// legitimate catalog. A peer that keeps returning full pages
// forever must fail, not loop the SSR render.
const MAX_PAGES = 500;

/**
 * Collect every row from a limit/offset endpoint. Stops on the
 * first short page; an exact multiple of the page size costs one
 * extra empty fetch. Rows are de-duplicated by id when present
 * so a row inserted mid-paging cannot appear twice.
 */
export async function collectPages<T extends { id?: string }>(
  fetchPage: (limit: number, offset: number) => Promise<T[]>,
  pageLimit: number = CATALOG_PAGE_LIMIT,
): Promise<T[]> {
  const rows: T[] = [];
  const seen = new Set<string>();
  let offset = 0;
  for (let page = 0; page < MAX_PAGES; page += 1) {
    const batch = await fetchPage(pageLimit, offset);
    for (const row of batch) {
      if (row.id !== undefined) {
        if (seen.has(row.id)) continue;
        seen.add(row.id);
      }
      rows.push(row);
    }
    offset += batch.length;
    if (batch.length < pageLimit) {
      return rows;
    }
  }
  throw new Error("Catalog list exceeds the pagination bound");
}

/** Split ids into server-accepted batch chunks. */
export function chunkIds(
  ids: string[],
  size: number = CATALOG_BATCH_LIMIT,
): string[][] {
  const chunks: string[][] = [];
  for (let start = 0; start < ids.length; start += size) {
    chunks.push(ids.slice(start, start + size));
  }
  return chunks;
}
