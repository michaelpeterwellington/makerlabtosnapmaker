#!/usr/bin/env bash
# READ-ONLY probe of a Snapmaker U1's Moonraker API. Sends only GET requests:
# nothing here uploads, starts, moves, heats or changes configuration.
# usage: PRINTER=192.168.1.50 ./probe.sh        (or a Tailscale 100.x address)
#        API_KEY=... PRINTER=... ./probe.sh     (only if Moonraker web auth is on)
set -u
: "${PRINTER:?set PRINTER to the U1's IP address}"
BASE="http://$PRINTER:7125"
H=(); [ -n "${API_KEY:-}" ] && H=(-H "X-Api-Key: $API_KEY")
get() { echo; echo "### GET $1"; curl -s -m 10 "${H[@]}" "$BASE$1" | (command -v jq >/dev/null && jq "${2:-.}" || cat); }

get /server/info '.result | {klippy_state, moonraker_version, components}'
get /printer/info '.result | {state, software_version, hostname}'
get /access/info
get /server/job_queue/status
get /printer/objects/list '.result.objects'
get '/printer/objects/query?print_task_config=filament_vendor,filament_type,filament_sub_type,filament_color_rgba,filament_color_multi,filament_exist,filament_official,filament_soft,extruder_map_table,extruders_used,auto_bed_leveling,flow_calibrate,time_lapse_camera'
get '/printer/objects/query?extruder=nozzle_diameter,nozzle_volume_type&extruder1=nozzle_diameter,nozzle_volume_type&extruder2=nozzle_diameter,nozzle_volume_type&extruder3=nozzle_diameter,nozzle_volume_type'
get '/printer/objects/query?filament_detect'
get '/printer/objects/query?print_stats&virtual_sdcard&display_status'
get '/server/files/list?root=gcodes' '.result[:5]'
echo; echo "### Also check port 80 proxy"; curl -s -m 10 "http://$PRINTER/server/info" | head -c 200; echo
