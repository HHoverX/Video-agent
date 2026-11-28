import { expect, it, vi } from 'vitest'

import { api } from './api'
import { askVideoQa } from './rag'
import type { QaResponse } from './rag'

vi.mock('./api', () => ({
  api: { post: vi.fn() },
}))

it('posts to the unified QA route and returns its citations', async () => {
  const response: QaResponse = {
    answer: '视频介绍了缓存。',
    strategy: 'RULE_TIME',
    toolsUsed: ['GET_TRANSCRIPT_BY_TIME'],
    citations: [
      { sourceType: 'TRANSCRIPT_TIME', startMs: 1000, endMs: 2000, text: '缓存' },
    ],
  }
  vi.mocked(api.post).mockResolvedValueOnce({ data: response })

  await expect(askVideoQa(42, '00:01 讲了什么？')).resolves.toEqual(response)
  expect(api.post).toHaveBeenCalledExactlyOnceWith('/videos/42/qa', { question: '00:01 讲了什么？' })
})
