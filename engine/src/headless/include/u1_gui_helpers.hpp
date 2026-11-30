// U1 Bridge phone engine: the two GUI-library helpers Snapmaker Orca's CLI calls, without the GUI.
// Bodies are copied from src/slic3r/GUI/BitmapCache.cpp and src/slic3r/GUI/Plater.cpp (v2.4.2).
#pragma once

#include <fcntl.h>
#include <string>
#include <vector>

// Declarations the CLI used to get transitively through the GUI headers (Plater.hpp etc.).
#include "libslic3r/Preset.hpp"
#include "libslic3r/PresetBundle.hpp"

// GUI translation macro; the phone engine has no translations, so it is the identity.
#ifndef _u8L
#define _u8L(s) std::string(s)
#endif

namespace Slic3r {
class DynamicPrintConfig;
namespace GUI {

class BitmapCache
{
public:
    // "#RRGGBB" or "#RRGGBBAA" -> rgba_out[4]; alpha defaults to 255.
    static bool parse_color4(const std::string &scolor, unsigned char *rgba_out);
};

// Extra flush volume per filament (nozzle volume minus long-retraction-on-cut), used by the CLI
// when it recalculates the flush matrix for changed filament colours.
std::vector<int> get_min_flush_volumes(const DynamicPrintConfig &full_config);

} // namespace GUI
} // namespace Slic3r
