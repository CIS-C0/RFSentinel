# Extra script of build.py --emu: prebuilt libraries call EmuRadio.cpp, and link-time optimization breaks such calls.
Import("env")
# PlatformIO can load this twice: the second pass gets the object the first one made, and leaves it alone.
env.AddBuildMiddleware(lambda env, node: env.Object(node, CCFLAGS=env["CCFLAGS"] + ["-fno-lto"]) if str(node).endswith(".cpp") else node,
                       "*EmuRadio.cpp")
