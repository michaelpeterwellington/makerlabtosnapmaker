// U1 Bridge Android engine: STEP import needs OpenCASCADE, which the phone build leaves out.
// Same public API as Snapmaker Orca's Format/STEP.hpp minus the OCCT types; every entry point
// reports failure. (Models from MakerWorld arrive as 3MF, so nothing on the phone path uses this.)
#ifndef slic3r_Format_STEP_hpp_
#define slic3r_Format_STEP_hpp_

#include <boost/filesystem/path.hpp>
#include <boost/filesystem.hpp>
#include <atomic>
#include <functional>
#include <string>

namespace fs = boost::filesystem;

namespace Slic3r {

class TriangleMesh;
class ModelObject;
class Model;

const int LOAD_STEP_STAGE_READ_FILE          = 0;
const int LOAD_STEP_STAGE_GET_SOLID          = 1;
const int LOAD_STEP_STAGE_GET_MESH           = 2;
const int LOAD_STEP_STAGE_NUM                = 3;
const int LOAD_STEP_STAGE_UNIT_NUM           = 5;

typedef std::function<void(int load_stage, int current, int total, bool& cancel)> ImportStepProgressFn;
typedef std::function<void(bool isUtf8)> StepIsUtf8Fn;

extern bool load_step(const char *path, Model *model,
                      bool& is_cancel,
                      double linear_defletion = 0.003,
                      double angle_defletion = 0.5,
                      bool isSplitCompound = false,
                      ImportStepProgressFn proFn = nullptr,
                      StepIsUtf8Fn isUtf8Fn = nullptr,
                      long& mesh_face_num = *(new long(-1)));

class StepPreProcessor {
public:
    bool preprocess(const char* path, std::string &output_path);
    static bool isUtf8File(const char* path);
    static bool isUtf8(const std::string str);
};

class Step
{
public:
    Step(fs::path path, ImportStepProgressFn stepFn = nullptr, StepIsUtf8Fn isUtf8Fn = nullptr);
    Step(std::string path, ImportStepProgressFn stepFn = nullptr, StepIsUtf8Fn isUtf8Fn = nullptr);
    bool load();
    unsigned int get_triangle_num(double linear_defletion, double angle_defletion);
    unsigned int get_triangle_num_tbb(double linear_defletion, double angle_defletion);
    void clean_mesh_data();
    std::atomic<bool> m_stop_mesh;
private:
    std::string m_path;
};

}; // namespace Slic3r

#endif /* slic3r_Format_STEP_hpp_ */
