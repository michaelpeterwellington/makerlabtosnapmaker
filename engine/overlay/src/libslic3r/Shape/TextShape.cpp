// U1 Bridge Android engine: text shapes are built with OpenCASCADE fonts in Snapmaker Orca; the
// phone engine has none. Text objects already meshed inside a 3MF slice normally.
#include "TextShape.hpp"

namespace Slic3r {

std::vector<std::string> init_occt_fonts() { return {}; }

void load_text_shape(const char *, const char *, const float, const float, bool, bool, TextResult &text_result)
{
    text_result.text_mesh  = TriangleMesh();
    text_result.text_width = 0.;
}

std::map<std::string, std::string> get_occt_fonts_maps() { return {}; }

} // namespace Slic3r
