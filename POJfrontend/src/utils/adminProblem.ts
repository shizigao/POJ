import type { ProblemStatus } from '../api/types'
import { pageQuery } from './pageQuery'

export function readProblemStatus(value: unknown): ProblemStatus | undefined {
  return value === 'DRAFT' || value === 'PUBLISHED' ? value : undefined
}

export function problemStatusLabel(status: ProblemStatus): string {
  const labels: Record<ProblemStatus, string> = {
    DRAFT: '草稿',
    PUBLISHED: '已发布',
  }
  return labels[status] ?? status
}

export function adminProblemQuery(page: number, status?: ProblemStatus) {
  return { ...pageQuery(page), status }
}