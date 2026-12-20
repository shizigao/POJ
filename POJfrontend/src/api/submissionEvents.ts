import { request } from './http'
import type { SubmissionStatus } from './types'

const statuses: SubmissionStatus[] = [
    'PENDING', 'RUNNING', 'AC', 'WA', 'CE', 'RE', 'TLE', 'OLE', 'SYSTEM_ERROR',
]

export function inProgress(status: SubmissionStatus | undefined) {
    return status === 'PENDING' || status === 'RUNNING'
}

// 针对本项目约定的 status 事件，支持 LF、CRLF、注释和跨网络包的分帧。
function parseFrame(frame: string): SubmissionStatus | undefined {
    const lines = frame.split(/\r?\n/)
    const event = lines.find(line => line.startsWith('event:'))?.slice(6).trim()
    if (event !== 'status') return
    const value = lines.find(line => line.startsWith('data:'))?.slice(5).trim()
    const status = statuses.find(item => item === value)
    if (!status) throw new Error('无法识别判题状态')
    return status
}

export async function watchSubmission(
    id: string,
    token: string,
    signal: AbortSignal,
    onStatus: (status: SubmissionStatus) => void,
) {
    // 外层控制页面生命周期，内层只控制这一条流和空闲超时。
    const stream = new AbortController()
    const stop = () => stream.abort()
    if (signal.aborted) return
    signal.addEventListener('abort', stop, { once: true })
    let timer: number | undefined
    function resetTimer() {
        window.clearTimeout(timer)
        timer = window.setTimeout(stop, 25000)
    }

    resetTimer()
    try {
        const response = await request(`/api/submissions/${encodeURIComponent(id)}/events`, {
            token,
            headers: { Accept: 'text/event-stream' },
            cache: 'no-store',
            signal: stream.signal,
        })
        if (!response.body || !response.headers.get('Content-Type')?.startsWith('text/event-stream')) {
            throw new Error('未收到事件流')
        }

        const reader = response.body.getReader()
        const decoder = new TextDecoder()
        let buffer = ''
        try {
            while (!stream.signal.aborted) {
                const { value, done } = await reader.read()
                if (done) break
                resetTimer() // 收到注释心跳也说明链路仍有数据到达。
                buffer += decoder.decode(value, { stream: true })
                const frames = buffer.split(/\r?\n\r?\n/)
                buffer = frames.pop() ?? ''
                if (buffer.length > 4096) throw new Error('事件帧过长')
                for (const frame of frames) {
                    const status = parseFrame(frame)
                    if (!status) continue
                    onStatus(status)
                    if (!inProgress(status)) return
                }
            }
        } finally {
            reader.releaseLock()
        }
    } finally {
        window.clearTimeout(timer)
        signal.removeEventListener('abort', stop)
        stop()
    }
}
