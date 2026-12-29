"""CSV readers shared by active and archived runs. Call from a worker thread."""
import os

import pandas as pd


def build_profile_result(profile_paths):
    result = {}
    series = []
    for profile_path in profile_paths:
        df = pd.read_csv(profile_path)
        # Legacy profiles with no stages end in a comma. Pandas creates a phantom NaN column.
        if len(df.columns) > 3 and df.columns[-1].startswith("Unnamed:") and df.iloc[:, -1].isna().all():
            df = df.iloc[:, :-1]
        # Keep missing measurements as gaps. Starlette rejects non-finite JSON numbers.
        df = df.replace([float("inf"), float("-inf")], float("nan"))
        df = df.astype(object).where(df.notna(), None)
        result = {
            "name": df.iloc[:, 0].name,
            "x_axis": df.iloc[:, 0].to_list(),
            "series": series
        }
        stage_times = df.to_dict('list')
        for i in range(0, 3):
            stage_times.pop(df.iloc[:, i].name)
        series.append({
            "checker": os.path.basename(profile_path).split("-")[0],
            "time": df.iloc[:, 1].to_list(),
            "memory": df.iloc[:, 2].to_list(),
            "stage_times": stage_times
        })
    return result


def runtime_info(path):
    frame = pd.read_csv(path)
    return dict(x_axis=frame.iloc[:, 0].to_list(), cpu=frame.iloc[:, 1].to_list(),
                memory=frame.iloc[:, 2].to_list())


def runtime_stages(path):
    rows = pd.read_csv(path).to_dict("records")
    return [dict(begin_timestamp=row["timestamp"], stage=row["stage"],
                 end_timestamp=rows[i + 1]["timestamp"] if i + 1 < len(rows) else 0xffffffff)
            for i, row in enumerate(rows)]
