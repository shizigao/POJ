const MAX_PAGE = 2_147_483_647

export function readPage(value: unknown): number {
  if (typeof value !== 'string' || !/^[1-9]\d*$/.test(value)) return 1

  const page = Number(value)
  return Number.isSafeInteger(page) && page <= MAX_PAGE ? page : 1
}

export function pageQuery(page: number): { page?: string } {
  return page === 1 ? {} : { page: String(page) }
}