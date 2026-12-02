"""Replace the two public assets after verifying their uploaded SHA-256 digests."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

TAG = "v1.1.1"
OLD_COMMIT = "4ea907e68e674f4ac8246020005424a2461d0767"
NEW_COMMIT = os.environ["EXPECTED_SOURCE"]
REPO = os.environ["GITHUB_REPOSITORY"]
RELEASE_ID = 465285091
PREFIX = f"repos/{REPO}"
DIST = Path("build/desktop/dist")
ORIGINAL = {
    "FileHub-1.1.1.msi": (818825583, "sha256:939fbe36d9837e905adb3f5d0d505f9718639e2f3c97894e0149b6c6e459a281"),
    "FileHub-1.1.1-portable.zip": (818825586, "sha256:e64055562c2aed6e1c53335636ed9028356625c966667025c92b75f51d389048"),
}
NOTE = "本次更新保留 v1.1.1 版本号，已将桌面、托盘和网页的应用图标更正为松绿色笔尖。已安装早期 v1.1.1 的用户可能需要重新安装。"


def api(path, method="GET", body=None):
    args = ["gh", "api", "-X", method, PREFIX + "/" + path]
    if body is not None:
        args.extend(["--input", "-"])
    result = subprocess.run(args, input=None if body is None else json.dumps(body).encode(), stdout=subprocess.PIPE, check=True)
    return json.loads(result.stdout) if result.stdout.strip() else None


def release():
    r = api(f"releases/{RELEASE_ID}")
    if r["tag_name"] != TAG or r["draft"] or r.get("immutable"):
        raise RuntimeError("Release identity or mutability changed")
    return r


def tag_head():
    return api("git/ref/tags/" + TAG)["object"]["sha"]


def rename(asset_id, name):
    api(f"releases/assets/{asset_id}", "PATCH", {"name": name})


def pending(name):
    return name + ".pending-" + NEW_COMMIT[:12]


def backup(name):
    return name + ".previous-" + OLD_COMMIT[:12]


def verify(asset, digest, size):
    if asset["state"] != "uploaded" or asset.get("digest") != digest or asset["size"] != size:
        raise RuntimeError("Uploaded content differs: " + asset["name"])


def publish():
    assert REPO == "YZ3169/file-hub" and NEW_COMMIT != OLD_COMMIT
    assert subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip() == NEW_COMMIT
    assert tag_head() in (OLD_COMMIT, NEW_COMMIT)
    sums = {}
    for name, (_, old_digest) in ORIGINAL.items():
        path = DIST / name
        with path.open("rb") as inp:
            checksum = "sha256:" + hashlib.file_digest(inp, "sha256").hexdigest()
        assert checksum != old_digest
        sums[name] = (checksum, path.stat().st_size)

    if tag_head() == OLD_COMMIT:
        staged_ids = {}
        with tempfile.TemporaryDirectory(dir=os.environ["RUNNER_TEMP"]) as upload_dir:
            for name, (old_id, old_digest) in ORIGINAL.items():
                assets = release()["assets"]
                old = next(a for a in assets if a["id"] == old_id)
                assert old["digest"] == old_digest and old["name"] in (name, backup(name))
                existing = next((a for a in assets if a["name"] in (pending(name), name) and a["id"] != old_id), None)
                if existing is None:
                    staged = Path(upload_dir) / pending(name)
                    shutil.copyfile(DIST / name, staged)
                    subprocess.run(["gh", "release", "upload", TAG, str(staged), "--repo", REPO], check=True)
                    existing = next(a for a in release()["assets"] if a["name"] == pending(name))
                verify(existing, *sums[name])
                staged_ids[name] = existing["id"]
        try:
            assert tag_head() == OLD_COMMIT
            for name, (old_id, _) in ORIGINAL.items():
                states = {a["id"]: a for a in release()["assets"]}
                if states[old_id]["name"] == name:
                    rename(old_id, backup(name))
                if states[staged_ids[name]]["name"] == pending(name):
                    rename(staged_ids[name], name)
            current = {a["name"]: a for a in release()["assets"]}
            for name, staged_id in staged_ids.items():
                assert current[name]["id"] == staged_id
                verify(current[name], *sums[name])
            ref = "refs/tags/" + TAG
            subprocess.run(["git", "push", f"--force-with-lease={ref}:{OLD_COMMIT}", "origin", f"{NEW_COMMIT}:{ref}"], check=True)
        except Exception:
            if tag_head() == OLD_COMMIT:
                states = {a["id"]: a for a in release()["assets"]}
                for name, (old_id, _) in ORIGINAL.items():
                    if states[staged_ids[name]]["name"] == name:
                        rename(staged_ids[name], pending(name))
                    if states[old_id]["name"] == backup(name):
                        rename(old_id, name)
            raise
    assert tag_head() == NEW_COMMIT
    published = release()
    live = {a["name"]: a for a in published["assets"]}
    for name in ORIGINAL:
        verify(live[name], *sums[name])
    body = published["body"] or ""
    if NOTE not in body:
        body = NOTE + "\n\n" + body
    api(f"releases/{RELEASE_ID}", "PATCH", {"target_commitish": NEW_COMMIT, "body": body})
    for name, (old_id, old_digest) in ORIGINAL.items():
        previous = live.get(backup(name))
        if previous is not None:
            assert previous["id"] == old_id and previous["digest"] == old_digest
            api(f"releases/assets/{old_id}", "DELETE")
        print(name, sums[name][0], flush=True)


if __name__ == "__main__":
    publish()
