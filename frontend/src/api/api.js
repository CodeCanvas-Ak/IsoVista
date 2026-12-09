import request from '@/utils/request'

const historyCountUrl = "/history_count"

export function get_history_count() {
    return request.get(historyCountUrl)
}

const bugCountUrl = "/bug_count"

export function get_bug_count() {
    return request.get(bugCountUrl)
}

const runUrl = "/run"

export function run(params) {
    return request.post(runUrl, params)
}

const bugListUrl = "/bug_list"

export function get_bug_list() {
    return request.get(bugListUrl)
}

const runListUrl = "/run_list"

export function get_run_list() {
    return request.get(runListUrl)
}

const downloadUrl = "/download/"

export function download_bug(bug_id) {
    return request.get(downloadUrl + encodeURIComponent(bug_id), {
        responseType: 'blob'
    })
}

const downloadRunUrl = "/download_run/"

export function download_run(run_id) {
    return request.get(downloadRunUrl + encodeURIComponent(run_id), {
        responseType: 'blob'
    })
}

const viewUrl = "/view/"

export function get_graph(bug_id) {
    return request.get(viewUrl + encodeURIComponent(bug_id))
}

export function download_dot(bug_id) {
    return request.get('/download_dot/' + encodeURIComponent(bug_id), {
        responseType: 'blob'
    })
}

const currentLogUrl = "/current_log"

export function get_current_log(run) {
    return request.get(currentLogUrl, {params: {run}})
}

const bugTagUrl = "/bug/tag"

export function change_bug_tag(bug_id, tag_name, tag_type) {
    return request.post(bugTagUrl, {
        bug_id: bug_id,
        tag_name: tag_name,
        tag_type: tag_type
    })
}

const runProfileUrl = "/run_profile/"

export function get_run_profile(run_id) {
    return request.get(runProfileUrl + run_id)
}

const runtimeInfoUrl = "/runtime_info/"

export function get_runtime_info(run_id) {
    return request.get(runtimeInfoUrl + run_id)
}

export function get_run(run) {
    return request.get(runUrl + "/" + encodeURIComponent(run))
}

const currentRunInfoUrl = "/current_runtime_info"

export function get_current_runtime_info(run) {
    return request.get(currentRunInfoUrl, {params: {run}})
}

const currentProfileUrl = "/current_profile"

export function get_current_profile(run) {
    return request.get(currentProfileUrl, {params: {run}})
}

const stopRunUrl = "/stop"

export function stop_run(run) {
    return request.put(stopRunUrl, null, {params: {run}})
}

const runtimeStageUrl = "/runtime_stage/"

export function get_runtime_stage(run_id) {
    return request.get(runtimeStageUrl + run_id)
}

const currentRunStageUrl = "/current_runtime_stage"

export function get_current_runtime_stage(run) {
    return request.get(currentRunStageUrl, {params: {run}})
}
