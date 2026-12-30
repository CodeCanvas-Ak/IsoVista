import request from '@/utils/request'

const runUrl = "/run"

export function run(params) {
    return request.post(runUrl, params)
}

export function get_checkers() {
    return request.get("/checkers")
}

export function get_packaged_histories() {
    return request.get("/packaged_histories")
}

export function get_bug_list() {
    return request.get("/bug_list")
}

export function get_run_list() {
    return request.get("/run_list")
}

export function download_bug(bug_id) {
    return request.get("/download/" + encodeURIComponent(bug_id), {
        responseType: 'blob'
    })
}

export function download_run(run_id) {
    return request.get("/download_run/" + encodeURIComponent(run_id), {
        responseType: 'blob'
    })
}

export function get_graph(bug_id) {
    return request.get("/view/" + encodeURIComponent(bug_id))
}

export function download_dot(bug_id) {
    return request.get('/download_dot/' + encodeURIComponent(bug_id), {
        responseType: 'blob'
    })
}

export function get_current_log(run) {
    return request.get("/current_log", {params: {run}})
}

export function change_bug_tag(bug_id, tag_name, tag_type) {
    return request.post("/bug/tag", {
        bug_id, tag_name, tag_type
    })
}

export function get_run_profile(run_id) {
    return request.get("/run_profile/" + run_id)
}

export function get_runtime_info(run_id) {
    return request.get("/runtime_info/" + run_id)
}

export function get_run(run) {
    return request.get(runUrl + "/" + encodeURIComponent(run))
}

export function get_current_runtime_info(run) {
    return request.get("/current_runtime_info", {params: {run}})
}

export function get_current_profile(run) {
    return request.get("/current_profile", {params: {run}})
}

export function stop_run(run) {
    return request.put("/stop", null, {params: {run}})
}

export function get_runtime_stage(run_id) {
    return request.get("/runtime_stage/" + run_id)
}

export function get_current_runtime_stage(run) {
    return request.get("/current_runtime_stage", {params: {run}})
}

export function download_diagnostics(run) {
    return request.get("/diagnostics/bundle", {params: {run}, responseType: 'blob'})
}
