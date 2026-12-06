"""Static checks for actual FluidSynth ZIP and ONNX Runtime Android AAR bytes.
Requires Python 3 and GNU readelf. Does not load or execute native code.
"""
import argparse
import io
import pathlib
import re
import subprocess
import tempfile
import zipfile

FLUID = {
    "libFLAC.so", "libfluidsynth-assetloader.so", "libfluidsynth.so",
    "liboboe.so", "libogg.so", "libopus.so", "libsndfile.so",
    "libvorbis.so", "libvorbisenc.so", "libvorbisfile.so",
}
ORT = {"libonnxruntime.so", "libonnxruntime4j_jni.so"}
PLATFORM = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so",
            "libOpenSLES.so", "libc++_shared.so"}  # libc++ must be packaged by the NDK build.
SYMBOLS = """new_fluid_settings delete_fluid_settings fluid_settings_setnum
fluid_settings_setstr new_fluid_synth delete_fluid_synth fluid_synth_sfload
fluid_synth_program_select new_fluid_player delete_fluid_player
fluid_player_set_playback_callback fluid_player_add fluid_player_play
fluid_player_get_status fluid_synth_write_s16 fluid_midi_event_get_type
fluid_midi_event_get_channel fluid_midi_event_get_control
fluid_synth_handle_midi_event""".split()


def readelf(path, *args):
    return subprocess.check_output(["readelf", *args, str(path)], text=True)


def verify(fluid, ort):
    with zipfile.ZipFile(fluid) as zf, zipfile.ZipFile(ort) as za:
        for z in (zf, za):
            assert z.testzip() is None, f"Corrupt archive: {z.filename}"
            assert len(z.namelist()) == len(set(z.namelist())), "Duplicate archive paths"
        assert "include/fluidsynth.h" in zf.namelist()
        with zipfile.ZipFile(io.BytesIO(za.read("classes.jar"))) as jar:
            for cls in ("OrtEnvironment", "OrtSession", "OnnxTensor", "TensorInfo"):
                assert "ai/onnxruntime/" + cls + ".class" in jar.namelist()
        for abi, machine in (("arm64-v8a", "AArch64"), ("x86_64", "Advanced Micro Devices X86-64")):
            with tempfile.TemporaryDirectory() as tmp:
                root = pathlib.Path(tmp)
                for archive, prefix, names in ((zf, "lib", FLUID), (za, "jni", ORT)):
                    for name in sorted(names):
                        p = root / name
                        p.write_bytes(archive.read(f"{prefix}/{abi}/{name}"))
                        header = readelf(p, "-h")
                        assert re.search(r"Machine:\s*" + re.escape(machine) + r"\s*$", header, re.M), name
                        assert re.search(r"Class:\s*ELF64", header), name
                        dynamic = readelf(p, "-d")
                        needed = set(re.findall(r"\(NEEDED\).*?\[(.*?)\]", dynamic))
                        missing = needed - FLUID - ORT - PLATFORM
                        assert not missing, (abi, name, sorted(missing))
                        sonames = re.findall(r"\(SONAME\).*?\[(.*?)\]", dynamic)
                        assert not sonames or sonames == [name], (abi, name, sonames)
                        loads = [line.split()[-1] for line in readelf(p, "-lW").splitlines()
                                 if line.strip().startswith("LOAD ")]
                        assert loads and all(int(x, 16) >= 16384 for x in loads), (abi, name, loads)
                        if name == "libfluidsynth.so":
                            lines = readelf(p, "--dyn-syms", "--wide").splitlines()
                            for symbol in SYMBOLS:
                                assert any(" UND " not in line and
                                           re.search(r"\b" + re.escape(symbol) + r"(?:@@\S+)?$", line)
                                           for line in lines), (abi, symbol)
                        print(abi, name, "dependencies and ELF alignment OK")
    print("Native archive static preflight passed; APK packaging and Android linking remain separate gates.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("fluid", type=pathlib.Path)
    parser.add_argument("ort", type=pathlib.Path)
    args = parser.parse_args()
    verify(args.fluid, args.ort)
