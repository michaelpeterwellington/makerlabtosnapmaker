// U1 Bridge Android engine: STEP import stub (see STEP.hpp).
#include "STEP.hpp"
#include "libslic3r/Model.hpp"

namespace Slic3r {

bool load_step(const char *, Model *, bool &, double, double, bool, ImportStepProgressFn, StepIsUtf8Fn, long &)
{
    return false;
}

bool StepPreProcessor::preprocess(const char *path, std::string &output_path)
{
    output_path = path ? path : "";
    return false;
}
bool StepPreProcessor::isUtf8File(const char *) { return true; }
bool StepPreProcessor::isUtf8(const std::string) { return true; }

Step::Step(fs::path path, ImportStepProgressFn, StepIsUtf8Fn) : m_path(path.string()) { m_stop_mesh.store(false); }
Step::Step(std::string path, ImportStepProgressFn, StepIsUtf8Fn) : m_path(std::move(path)) { m_stop_mesh.store(false); }
bool Step::load() { return false; }
unsigned int Step::get_triangle_num(double, double) { return 0; }
unsigned int Step::get_triangle_num_tbb(double, double) { return 0; }
void Step::clean_mesh_data() {}

} // namespace Slic3r
