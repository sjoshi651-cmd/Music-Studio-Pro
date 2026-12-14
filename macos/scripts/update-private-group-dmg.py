#!/usr/bin/env python3
"""Private incremental Group Playback DMG. Preserve pinned offline assets."""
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
BASE_ID="1V1rRHnM5OpIOOwe1j8sJcFfgykIWdkRn"
BASE_SHA="c482d9942531356efb6a7bc16d95406bbc4fd24537fc2441aec41463dfb0b450"
NAME="Music-Studio-Pro-1.1.7-Mac-ARM64-private-offline-group-playback-development.dmg"

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--executable",type=Path,required=True)
    p.add_argument("--output",type=Path,required=True)
    a=p.parse_args()
    base=runpy.run_path(str(SCRIPTS/"package-private-offline.py"))
    drive_tools=runpy.run_path(str(SCRIPTS/"private-drive-offline.py"))
    require,run,digest,mount,verify_payload=(base[k] for k in ("require","run","digest","mount","verify_payload"))
    from restore_parity_inputs import download
    require(sys.platform=="darwin" and platform.machine()=="arm64","Native ARM64 required")
    exe=a.executable.resolve(strict=True)
    require(run("lipo","-archs",exe,capture_output=True,text=True).stdout.strip()=="arm64","Native executable required")
    out=a.output.absolute()
    require(not out.exists() and out.parent.is_dir(),"New output directory required")
    api=drive_tools["drive"]()
    folder=drive_tools["private_folder"](api)
    meta=api.files().get(fileId=BASE_ID,fields="id,size,sha256Checksum,ownedByMe,shared,parents").execute()
    require(meta.get("ownedByMe") is True and meta.get("shared") is False and folder in meta.get("parents",[]) and meta.get("sha256Checksum")==BASE_SHA,"Original private Drive DMG identity mismatch")
    require(shutil.disk_usage(out.parent).free>=36*1024**3,"Insufficient runner disk for incremental private DMG")
    require(drive_tools["capacity"](api)>=int(meta["size"])+1024**3,"Insufficient Drive space")
    revision=subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip()
    with tempfile.TemporaryDirectory(prefix=".msp-group-",dir=out.parent) as tmp:
        work=Path(tmp);source=work/"base.dmg"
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
        source.unlink()
        app=stage/"Music Studio Pro.app"
        target=app/"Contents/MacOS/MusicStudioPro"
        shutil.copyfile(exe,target);target.chmod(0o755)
        run("/usr/libexec/PlistBuddy","-c","Set :CFBundleVersion 10",app/"Contents/Info.plist")
        report_path=app/"Contents/Resources/OfflineBundle/bundle-report.json"
        report=json.loads(report_path.read_text())
        report.update(group_playback=True,group_playback_revision=revision,previous_offline_dmg_sha256=BASE_SHA,production_backend="CPU")
        report_path.write_text(json.dumps(report,indent=2)+"\n")
        with (stage/"Private Offline Setup.txt").open("a") as f:
            f.write("\nMIDI Group Playback: select stems using MIDI checkboxes, Convert Selected Stems to MIDI, select the Group checkbox beside each MIDI, choose original/confirmed/preview audio, then Play Group. Unconfirmed rendered previews are available during the current project session only; the final mix and confirmed replacements remain unchanged.\n")
        (stage/"Applications").symlink_to("/Applications")
        run("codesign","--force","--deep","--sign","-",app)
        run("codesign","--verify","--deep","--strict",app)
        verify_payload(app)
        image=work/NAME
        run("hdiutil","create","-volname","Music Studio Pro Group Playback","-srcfolder",stage,"-format","UDZO",image)
        run("hdiutil","verify",image)
        check=work/"mounted";check.mkdir()
        mount(image,check)
        try:
            installed=check/"Music Studio Pro.app"
            run("codesign","--verify","--deep","--strict",installed)
            require(digest(installed/"Contents/MacOS/MusicStudioPro")==digest(target),"Mounted executable differs")
            verify_payload(installed)
        finally:
            run("hdiutil","detach",check)
        publish=work/"publish";publish.mkdir()
        sha=digest(image)
        shutil.move(image,publish/NAME)
        (publish/"Group-Playback-SHA256.txt").write_text(sha+"  "+NAME+"\n")
        report.update(status="private_development_group_playback_verified",dmg_sha256=sha)
        (publish/"group-playback-bundle-report.json").write_text(json.dumps(report,indent=2)+"\n")
        publish.rename(out)
    for path in sorted(out.iterdir()):
        require(drive_tools["private_folder"](api)==folder,"Private destination changed")
        drive_tools["upload"](api,folder,path)
    print("Updated private Group Playback DMG uploaded and verified",flush=True)
if __name__=="__main__":main()
