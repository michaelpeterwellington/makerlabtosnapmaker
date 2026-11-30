package com.u1bridge.app

/** Example payloads taken from docs/API.md. */
object Fixtures {
    /** Moonraker /printer/objects/query response for the spools query (shapes from API.md §1.1 / §2). */
    val SPOOLS_RESPONSE = """
    {"result": {"eventtime": 1234.5, "status": {
      "print_task_config": {
        "filament_vendor":    ["Snapmaker", "Snapmaker", "Snapmaker", "Generic"],
        "filament_type":      ["PLA", "PLA", "PLA", "PLA"],
        "filament_sub_type":  ["Basic", "Matte", "Basic", "NONE"],
        "filament_color_rgba":["F2F2EEFF", "C3322AFF", "1C1C1CFF", "2E5F35FF"],
        "filament_exist":     [true, true, true, true]
      },
      "extruder":  {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"},
      "extruder1": {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"},
      "extruder2": {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"},
      "extruder3": {"nozzle_diameter": 0.4, "nozzle_volume_type": "standard"}
    }}}
    """.trimIndent()

    val STATUS_PRINTING = """
    {"result": {"eventtime": 99.0, "status": {
      "print_stats": {"state": "printing", "filename": "Snoopy_with_Christmas_Gift_j7f3a2c.gcode",
                      "print_duration": 812.4, "message": "", "info": {"current_layer": 42, "total_layer": 400}},
      "virtual_sdcard": {"progress": 0.4213, "is_active": true},
      "display_status": {"progress": 0.42, "message": null}
    }}}
    """.trimIndent()

    /** The Job example from API.md §1.3. */
    val JOB_NEEDS_INPUT = """
    {
      "id": "j_7f3a2c9e",
      "name": "Snoopy with Christmas Gift",
      "state": "needs_input",
      "created_at": "2026-11-29T18:40:00Z",
      "updated_at": "2026-11-29T18:40:04Z",
      "analysis": {
        "plates": 1,
        "size_mm": [34.0, 55.0, 80.0],
        "source_printer": "Bambu Lab P1S",
        "creator_layer_height": 0.2,
        "filaments": [
          {"index": 1, "colour": "#FFFFFF", "type": "PLA"},
          {"index": 2, "colour": "#C12E1F", "type": "PLA"}
        ],
        "creator_settings": {"enable_support": "1", "support_type": "tree(auto)", "sparse_infill_density": "10%"}
      },
      "plan": {
        "assignments": [
          {"filament": 1, "toolhead": 0, "delta_e": 2.1, "level": "ok", "accepted": true},
          {"filament": 4, "toolhead": 3, "delta_e": 14.2, "level": "close", "accepted": false}
        ],
        "process_preset": "0.20mm Standard @Snapmaker U1 (0.4 nozzle)",
        "filament_presets": ["Snapmaker PLA Basic @U1", "Snapmaker PLA Matte @U1", "Snapmaker PLA Basic @U1", "Generic PLA"],
        "keep_creator_settings": true,
        "scale": 1.0,
        "toolheads_snapshot": [
          {"toolhead": 0, "type": "PLA", "colour": "#F2F2EE"},
          {"toolhead": 3, "type": "PLA", "colour": "#2E5F35"}
        ]
      },
      "questions": [
        {"id": "q_close_4", "kind": "close_match", "filament": 4, "toolhead": 3, "delta_e": 14.2,
         "message": "Green is only a close match for Dark green on T3 (ΔE 14)."}
      ],
      "result": null,
      "error": null
    }
    """.trimIndent()

    /** The `result` example from API.md §1.3, wrapped in a sliced job. */
    val JOB_SLICED = """
    {
      "id": "j_7f3a2c9e", "name": "Snoopy with Christmas Gift", "state": "sliced",
      "questions": [],
      "result": {
        "gcode_name": "Snoopy_with_Christmas_Gift_j7f3a2c.gcode",
        "gcode_bytes": 13697712,
        "estimate_s": 14061,
        "estimate_text": "3h 54m",
        "filament_g": [38.1, 9.6, 7.9, 10.4],
        "toolheads_used": [0, 1, 2, 3],
        "layer_count": 400,
        "start_options": {"map_table": [[0, 0], [1, 1], [2, 2], [3, 3]], "bed_level": 1, "flow_calibrate": 0, "time_lapse_camera": 0}
      },
      "error": null,
      "some_future_field": {"x": 1}
    }
    """.trimIndent()
}
