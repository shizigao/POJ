import type { SubmissionStatus } from '../api/types'

const STATUS_LABELS: Record<SubmissionStatus, string> = {
  PENDING: '等待判题',
  RUNNING: '正在判题',
  AC: '答案正确',
  WA: '答案错误',
  CE: '编译错误',
  RE: '运行错误',
  TLE: '运行超时',
  OLE: '输出超限',
  SYSTEM_ERROR: '判题系统错误',
}

export function submissionStatusLabel(status: SubmissionStatus): string {
  return STATUS_LABELS[status] ?? status
}
