# Extra script of build.py --emu: prebuilt libraries call EmuRadio.cpp, and link-time optimization breaks such calls.
Import("env")
env.AddBuildMiddleware(lambda env, node: env.Object(node, CCFLAGS=env["CCFLAGS"] + ["-fno-lto"]), "*EmuRadio.cpp")
