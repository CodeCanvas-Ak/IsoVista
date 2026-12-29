export function runStatus(run) {
    if (run.status !== 'Finished') {
        return { label: run.status, type: run.status === 'Failed' ? 'danger' : 'info' }
    }
    const checks = run.checker_results
    if (!checks?.length) {
        return { label: run.bug_count > 0 ? 'Violations found' : 'No check details', type: 'info' }
    }
    const rejected = checks.some(check => check.status === 'reject')
    const incomplete = checks.some(check => !['accept', 'reject'].includes(check.status))
    if (rejected) {
        return { label: incomplete ? 'Violations · incomplete' : 'Violations found', type: 'danger' }
    }
    return incomplete
        ? { label: 'Incomplete', type: 'warning' }
        : { label: 'All checks accepted', type: 'success' }
}

export function matchingBugUid(check, bugs, rejectIndex = 0) {
    if (!check || check.status !== 'reject' || !Array.isArray(bugs) || bugs.length === 0) {
        return null
    }
    const exact = bugs.filter(bug =>
        (!bug.checker || !check.checker || bug.checker === check.checker) &&
        (!bug.isolation || !check.isolation || bug.isolation === check.isolation)
    )
    if (exact.length === 1) {
        return exact[0].bug_uid
    }
    if (exact.length > 1 && exact[rejectIndex]) {
        return exact[rejectIndex].bug_uid
    }
    const byIsolation = bugs.filter(bug => bug.isolation && check.isolation && bug.isolation === check.isolation)
    if (byIsolation.length === 1) {
        return byIsolation[0].bug_uid
    }
    return bugs.length === 1 ? bugs[0].bug_uid : (bugs[rejectIndex]?.bug_uid ?? null)
}

export function checkerDetails(check) {
    if (!check) {
        return ''
    }
    if (check.error || check.skipped_reason) {
        return check.error || check.skipped_reason
    }
    if (check.status === 'reject' && !check.counterexample_ref) {
        const reason = check.counterexample_note ? ': ' + check.counterexample_note : ''
        return 'Rejected, but counterexample graph is unavailable' + reason
    }
    return ''
}
