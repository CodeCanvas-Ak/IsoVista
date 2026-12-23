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
