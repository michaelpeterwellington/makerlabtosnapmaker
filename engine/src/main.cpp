// U1 Bridge phone engine: entry point of `u1slice` (packaged in the APK as lib/arm64-v8a/libu1slice.so
// and started by the app as a child process).
//
// Takes exactly the arguments of Snapmaker Orca's desktop CLI, e.g.
//   u1slice --debug 2 --allow-newer-file --slice 0 --load-settings machine.json;process.json \
//           --load-filaments f0.json;f1.json --outputdir out model.3mf
// and writes the same outputs (plate_1.gcode, result.json) into --outputdir.
//
// Environment:
//   U1_RESOURCES_DIR  directory holding Snapmaker Orca's resources/ (profiles/Snapmaker, info ...)
//   TMPDIR            scratch directory (the app's cache dir)
#include <cstdio>
#include <exception>
#include <new>

#include <boost/nowide/iostream.hpp>

#include "Snapmaker_Orca.hpp"

int main(int argc, char **argv)
{
    std::set_new_handler([]() {
        // Out of memory: report it in a way the app can recognise, instead of a silent abort.
        std::fputs("u1slice: out of memory\n", stderr);
        std::fflush(stderr);
        std::_Exit(137);
    });
    try {
        return Slic3r::CLI().run(argc, argv);
    } catch (const std::exception &ex) {
        boost::nowide::cerr << "u1slice: unhandled exception: " << ex.what() << std::endl;
        return 250;
    }
}
