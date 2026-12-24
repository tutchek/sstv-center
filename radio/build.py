#!/usr/bin/env python3
"""Build SSTVLink.app (needs arm-none-eabi-gcc: scoop install extras/gcc-arm-none-eabi)."""
import pathlib, shutil, subprocess, sys

HERE = pathlib.Path(__file__).resolve().parent
SRC, OUT = HERE / "sstvlink", HERE / "build"
VER, VMA = "0.8", "0x20000280"


def tool(name):
    p = shutil.which(name) or shutil.which(name, path=str(pathlib.Path.home() / "scoop/apps/gcc-arm-none-eabi/current/bin"))
    return p or sys.exit(f"{name} not found")


def run(*a):
    subprocess.run([str(x) for x in a], check=True)


def main():
    OUT.mkdir(exist_ok=True)
    major, minor = VER.split(".")
    elf, bin_, app = OUT / "sstvlink.elf", OUT / "sstvlink.bin", OUT / "SSTVLink.app"
    run(tool("arm-none-eabi-gcc"), *"-mcpu=cortex-m0plus -mthumb -Os -fno-jump-tables -std=gnu11 -ffreestanding "
        "-fno-tree-loop-optimize -fno-builtin -fno-common -fomit-frame-pointer -ffunction-sections -fdata-sections -Wall -Wextra -Werror "
        "-fstack-usage -nostdlib -nostartfiles".split(),
        f"-DVER_MAJOR={major}", f"-DVER_MINOR={minor}", "-T", SRC / "app.ld", f"-Wl,--defsym,APP_VMA={VMA}",
        "-Wl,--gc-sections", "-Wl,--build-id=none", "-Wl,--no-warn-rwx-segments", f"-Wl,-Map={OUT / 'sstvlink.map'}",
        SRC / "sstvlink_app.c", "-lgcc", "-o", elf)
    run(tool("arm-none-eabi-objcopy"), "-O", "binary", elf, bin_)
    run(sys.executable, HERE / "sdk/pack_app.py", bin_, app, "--name", "SSTV Link", "--ver", VER, "--api-min", 5,
        "--vma", VMA, "--shortcut", "none", "--require", "serial", "--require", "beam2")
    subprocess.run([tool("arm-none-eabi-size"), str(elf)])
    print(f"{app}  code {bin_.stat().st_size} B")


if __name__ == "__main__":
    main()
