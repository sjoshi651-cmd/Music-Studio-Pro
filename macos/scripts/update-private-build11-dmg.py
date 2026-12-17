#!/usr/bin/env python3
"""Build 11 incremental private offline DMG. Preserve verified Build 10 and all old assets."""
import argparse
import json
import os
from pathlib import Path
import platform
import runpy
import shutil
import subprocess
import sys
import tempfile

SCRIPTS=Path(__file__).resolve().parent
BASE_ID="1OxY8VJykRE69MSplgKH7XRZRcK6kQMZ8"
BASE_SHA="7118831f3b0227b7bd6cffffc134006a75137dfd251824a2948b03247dae26a3"
NAME="Music-Studio-Pro-1.1.7-Mac-ARM64-private-offline-Build11-MDX23C-development.dmg"

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--executable",type=Path,required=True)
    p.add_argument("--output",type=Path,required=True)
    p.add_argument("--model",type=Path,required=True)
    p.add_argument("--native-report",type=Path,required=True,help="Native regression report, or native compile plus pinned portable reports in explicit compile-only mode")
    p.add_argument("--compile-only",action="store_true",help="Use passed portable regression; do not claim native runtime acceptance")
    p.add_argument("--base-dmg",type=Path,help="Exact local Build 10 DMG; local-only output, no Drive access")
    a=p.parse_args()
    base=runpy.run_path(str(SCRIPTS/"package-private-offline.py"))
    require,run,digest,mount,verify_payload=(base[k] for k in ("require","run","digest","mount","verify_payload"))
    from mdx_model_store import verify_model,NAME as MODEL_NAME,MODEL_SHA
    model=verify_model(a.model.resolve(strict=True))
    evidence=a.native_report.read_text()
    for marker in ("PASS production MDX23C five-head routing","PASS paused/resumed real MIDI byte equality","PASS corrupt window recomputed only"):
        require(marker in evidence,"Missing regression evidence: "+marker)
    if a.compile_only:
        for marker in ('"native_mac_verified": false',"BUILD11_LINUX_STAGE4 PASS","BUILD11_NATIVE_RELEASE_COMPILE arm64"):
            require(marker in evidence,"Missing compile-only gate: "+marker)
    else:
        for marker in ('"native_mac_verified": true',"BUILD11_APPLE_ACCEPTANCE"):
            require(marker in evidence,"Missing native regression gate: "+marker)
    require(sys.platform=="darwin" and platform.machine()=="arm64","Native ARM64 required")
    exe=a.executable.resolve(strict=True)
    require(run("lipo","-archs",exe,capture_output=True,text=True).stdout.strip()=="arm64","Native executable required")
    out=a.output.absolute()
    require(not out.exists() and out.parent.is_dir(),"New output directory required")
    require(shutil.disk_usage(out.parent).free>=36*1024**3,"Insufficient disk for incremental private DMG")
    local=a.base_dmg is not None
    if local:
        local_base=a.base_dmg.resolve(strict=True)
        require(local_base.is_file() and digest(local_base)==BASE_SHA,"Local Build 10 DMG checksum mismatch")
    else:
        from restore_parity_inputs import download
        drive_tools=runpy.run_path(str(SCRIPTS/"private-drive-offline.py"))
        api=drive_tools["drive"]()
        folder=drive_tools["private_folder"](api)
        meta=api.files().get(fileId=BASE_ID,fields="id,size,sha256Checksum,ownedByMe,shared,parents").execute()
        require(meta.get("ownedByMe") is True and meta.get("shared") is False and folder in meta.get("parents",[]) and meta.get("sha256Checksum")==BASE_SHA,"Original private Drive DMG identity mismatch")
        require(drive_tools["capacity"](api)>=int(meta["size"])+1024**3,"Insufficient Drive space")
    revision=subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip()
    with tempfile.TemporaryDirectory(prefix=".msp-build11-",dir=out.parent) as tmp:
        work=Path(tmp)
        if local:
            source=local_base
            print("Using exact local verified Build 10 DMG",flush=True)
        else:
            source=work/"base.dmg"
            print("Downloading exact verified private Offline DMG",flush=True)
            download(api,BASE_ID,source,BASE_SHA)
        stage=work/"stage";stage.mkdir()
        mounted=work/"base";mounted.mkdir()
        mount(source,mounted)
        try:
            old=mounted/"Music Studio Pro.app"
            run("codesign","--verify","--deep","--strict",old)
            run("ditto",old,stage/"Music Studio Pro.app")
            shutil.copyfile(mounted/"Private Offline Setup.txt",stage/"Private Offline Setup.txt")
        finally:
            run("hdiutil","detach",mounted)
        if not local:source.unlink()
        app=stage/"Music Studio Pro.app"
        target=app/"Contents/MacOS/MusicStudioPro"
        shutil.copyfile(exe,target);target.chmod(0o755)
        run("/usr/libexec/PlistBuddy","-c","Set :CFBundleVersion 11",app/"Contents/Info.plist")
        resources=app/"Contents/Resources"
        engine=resources/"Engine"
        # Replace ALL shipped Python workers from the exact compiled source revision.
        source_engine=SCRIPTS.parent/"engine"
        updated_workers={}
        for path in sorted(source_engine.glob("*.py")):
            if path.name.startswith("test_"):continue
            dest=engine/path.name
            shutil.copyfile(path,dest)
            updated_workers[path.name]=digest(dest)
        for name in ("requirements.txt","README.md"):
            shutil.copyfile(source_engine/name,engine/name)
        dest=resources/"OfflineBundle/VerifiedAssets/models"/MODEL_NAME
        require(not dest.exists(),"Unexpected prior MDX model in Build 10")
        shutil.copyfile(model,dest);verify_model(dest)
        def check_build11(app):
            verify_payload(app)
            res=app/"Contents/Resources";bundle=res/"OfflineBundle"
            for name,expected in updated_workers.items():
                require(digest(res/"Engine"/name)==expected,"Worker mismatch: "+name)
            verify_model(bundle/"VerifiedAssets/models"/MODEL_NAME)
            python=bundle/"Runtime/python/bin/python3.11"
            run(python,"-E","-s","-B",res/"Engine/offline_readiness.py","--apk",bundle/"original-release.apk","--assets",bundle/"VerifiedAssets","--all-specialists","--helper",bundle/"Native/studio-synth","--require-mdx")
            run(python,"-E","-s","-B","-c","import sys;sys.path.insert(0,sys.argv[1]);import desktop_job,desktop_transcription,mdx_model_store,midi_window_cache,desktop_replacement,project_google_login,project_drive_storage;print('Build 11 worker imports passed')",res/"Engine")
        report_path=app/"Contents/Resources/OfflineBundle/bundle-report.json"
        report=json.loads(report_path.read_text())
        report.update(build=11,source_revision=revision,previous_offline_dmg_sha256=BASE_SHA,production_backend="CPU",mdx23c_sha256=MODEL_SHA,mdx23c_bytes=model.stat().st_size,worker_sha256=updated_workers,native_stage3_verified=not a.compile_only,native_regression_verified=not a.compile_only,native_release_compiled=True,portable_regression_verified=a.compile_only,verification_scope="native_compiled_portable_regression" if a.compile_only else "native_regression",physical_m4_verified=False,notarized=False)
        report_path.write_text(json.dumps(report,indent=2)+"\n")
        with (stage/"Private Offline Setup.txt").open("a") as f:
            f.write("\nMIDI Group Playback: select stems using MIDI checkboxes, Convert Selected Stems to MIDI, select the Group checkbox beside each MIDI, choose original/confirmed/preview audio, then Play Group. Unconfirmed rendered previews are available during the current project session only; the final mix and confirmed replacements remain unchanged.\n")
        with (stage/"Private Offline Setup.txt").open("a") as f:
            f.write("\nBuild 11: MDX23C 5-Stem FP32 bundled. AI Engines can verify, restore or select its storage location. Saved MIDI batches reuse verified inference windows. Other and Drums resets preserve unrelated tracks. Background activity protects active work against App Nap; shutting down or closing the app stops processing.\n")
        with (stage/"Private Offline Setup.txt").open("a") as f:
            f.write("\nCross-platform projects (manual only): enable Google Drive API and configure Desktop OAuth and Android OAuth clients in the same Google Cloud project. If consent is in Testing, authorize the dedicated project account as a test user. In Project Google Account enter that email, choose the local Desktop OAuth client JSON, and complete browser consent. The session expires and must be reconnected; it is separate from model downloads. Open and save the current Mac project, then choose Cloud Backup to create an immutable revision. On Android use Cloud Restore and Load Project; reverse the direction using Android Cloud Backup and Mac Cloud Restore. Existing local project IDs are never overwritten; install exact required SoundFonts first. Some platform-specific refinement layouts and in-progress cache state cannot transfer. No automatic sync; offline local editing remains available. Live Google and native Mac verification are separate gates. Do not share tokens or OAuth client files.\n")
        if a.compile_only:
            with (stage/"Private Offline Setup.txt").open("a") as f:
                f.write("\nVerification scope: native ARM64 release compiled and package integrity verified; Linux regression passed. Additional native runtime/GUI regression deferred. Physical Mac M4 playback and lock-screen operation not verified.\n")
        (stage/"Applications").symlink_to("/Applications")
        run("codesign","--force","--deep","--sign","-",app)
        run("codesign","--verify","--deep","--strict",app)
        check_build11(app)
        image=work/NAME
        run("hdiutil","create","-volname","Music Studio Pro Build 11","-srcfolder",stage,"-format","UDZO",image)
        run("hdiutil","verify",image)
        check=work/"mounted";check.mkdir()
        mount(image,check)
        try:
            installed=check/"Music Studio Pro.app"
            run("codesign","--verify","--deep","--strict",installed)
            require(digest(installed/"Contents/MacOS/MusicStudioPro")==digest(target),"Mounted executable differs")
            require(run("/usr/libexec/PlistBuddy","-c","Print :CFBundleVersion",installed/"Contents/Info.plist",capture_output=True,text=True).stdout.strip()=="11","Wrong Build 11 version")
            check_build11(installed)
        finally:
            run("hdiutil","detach",check)
        publish=work/"publish";publish.mkdir()
        sha=digest(image)
        shutil.move(image,publish/NAME)
        (publish/"Build11-SHA256.txt").write_text(sha+"  "+NAME+"\n")
        report.update(status="private_development_build11_native_compiled_portable_regression" if a.compile_only else "private_development_build11_verified",dmg_sha256=sha)
        (publish/"build11-bundle-report.json").write_text(json.dumps(report,indent=2)+"\n")
        publish.rename(out)
    if local:
        print("BUILD11_PRIVATE_DMG local output created and SHA256 verified; not uploaded",flush=True)
    else:
        for path in sorted(out.iterdir()):
            require(drive_tools["private_folder"](api)==folder,"Private destination changed")
            drive_tools["upload"](api,folder,path)
        print("BUILD11_PRIVATE_DMG uploaded and SHA256 verified",flush=True)
if __name__=="__main__":main()
