// U1 Bridge Android engine: SVG import needs OpenCASCADE in Snapmaker Orca; not available here.
#include <string>
#include "svg.hpp"

namespace Slic3r {

bool load_svg(const char *, Model *, std::string &message)
{
    message = "SVG import is not available in the phone engine.";
    return false;
}

} // namespace Slic3r
