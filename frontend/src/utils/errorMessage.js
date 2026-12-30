/**
 * Extract a human-readable API error message from either {detail} (HTTPException) or {message}
 * (legacy JSON error responses such as /stop 409). Structured {code} stays in response.data.code
 * for programmatic handling while detail/message remains the user-facing text.
 */
export function extractErrorMessage(error, fallback) {
  const data = error?.response?.data
  if (data && typeof data === 'object') {
    if (typeof data.detail === 'string' && data.detail.trim()) return data.detail
    if (typeof data.message === 'string' && data.message.trim()) return data.message
  }
  return fallback
}
