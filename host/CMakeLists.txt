cmake_minimum_required(VERSION 3.20)
project(droppix LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

# --- Build-time version (git describe) ---
# Regenerated on every build (write-if-changed) so the embedded string tracks the
# current checkout. Only src/version.cpp includes the generated header, so a version
# change relinks that one TU rather than recompiling the GUI.
set(DROPPIX_VERSION_DIR ${CMAKE_CURRENT_BINARY_DIR}/generated)
set(DROPPIX_VERSION_HEADER ${DROPPIX_VERSION_DIR}/droppix_version.h)
add_custom_target(droppix_version_gen
  BYPRODUCTS ${DROPPIX_VERSION_HEADER}
  COMMAND ${CMAKE_COMMAND}
    -DSRC_DIR=${CMAKE_CURRENT_SOURCE_DIR}
    -DOUT=${DROPPIX_VERSION_HEADER}
    -P ${CMAKE_CURRENT_SOURCE_DIR}/cmake/GenerateVersion.cmake
  COMMENT "Resolving droppix version (git describe)")
# Ensure the header exists before the first configure-time compile scan.
if(NOT EXISTS ${DROPPIX_VERSION_HEADER})
  file(MAKE_DIRECTORY ${DROPPIX_VERSION_DIR})
  file(WRITE ${DROPPIX_VERSION_HEADER} "#pragma once\n#define DROPPIX_VERSION \"0.1.0\"\n")
endif()

# Locate the system libevdi runtime library (header is vendored).
find_library(EVDI_LIB NAMES evdi PATHS /usr/lib64 /lib64 REQUIRED)
message(STATUS "Using libevdi: ${EVDI_LIB}")

find_package(PkgConfig REQUIRED)
pkg_check_modules(FFMPEG REQUIRED IMPORTED_TARGET libavcodec libavutil libswscale)
pkg_check_modules(LIBUSB REQUIRED IMPORTED_TARGET libusb-1.0)  # AOA USB transport
find_package(Threads REQUIRED)
find_package(OpenSSL REQUIRED)

# Core library: sources are added by later tasks.
add_library(droppix_core
  src/edid.cpp
  src/cvt.cpp
  src/virtual_display.cpp
  src/capturer.cpp
  src/png_writer.cpp
  src/protocol.cpp
  src/software_encoder.cpp
  src/nvenc_encoder.cpp
  src/vaapi_encoder.cpp
  src/nv12_converter.cpp
  src/test_pattern_source.cpp
  src/evdi_frame_source.cpp
  src/transport_server.cpp
  src/socket_channel.cpp
  src/stream_daemon.cpp
  src/stat_accumulator.cpp
  src/stats_json.cpp
  src/input_map.cpp
  src/monitor_geometry.cpp
  src/input_injector.cpp
  src/mt_slots.cpp
  src/tap_gesture.cpp
  src/touch_gate.cpp
  src/mdns_browse.cpp
  src/audio_streamer.cpp
  src/tether_discovery.cpp
  src/aoa_channel.cpp
  src/aoa_connect.cpp
  src/aoa_scan.cpp
  src/desktop_backend.cpp
  src/gvariant_text.cpp
  src/mutter_state.cpp
  src/input_caps.cpp
  src/json_value.cpp
  src/sway_state.cpp
  src/hypr_state.cpp
  src/cosmic_state.cpp
  src/session_params.cpp
  src/encoder_factory.cpp
  src/ws_channel.cpp
  src/web_frontend.cpp
  src/web_root.cpp
  src/jpeg_stripe_encoder.cpp
  src/spacedesk_server.cpp
  src/spacedesk_client.cpp
  src/version.cpp
)
target_include_directories(droppix_core PUBLIC
  src
  third_party/evdi
  third_party/stb
  ${DROPPIX_VERSION_DIR}
)
add_dependencies(droppix_core droppix_version_gen)

# Optional: build web/dist via npm when Node is available (packaging / local).
find_program(DROPPIX_NPM npm)
if(DROPPIX_NPM)
  add_custom_target(web_client
    COMMAND ${DROPPIX_NPM} ci
    COMMAND ${DROPPIX_NPM} run build
    WORKING_DIRECTORY ${CMAKE_SOURCE_DIR}/../web
    COMMENT "Building host-served web PWA into web/dist"
  )
endif()
target_link_libraries(droppix_core PUBLIC ${EVDI_LIB} PkgConfig::FFMPEG PkgConfig::LIBUSB OpenSSL::SSL OpenSSL::Crypto)

add_executable(droppix_spike src/spike_main.cpp)
target_link_libraries(droppix_spike PRIVATE droppix_core)

add_executable(droppix_stream src/stream_main.cpp)
target_link_libraries(droppix_stream PRIVATE droppix_core)

# Acceptance check for the spacedesk CLIENT direction: connects droppix's own client
# code to a real spacedesk server and reports what it decodes.
add_executable(spacedesk_probe tools/spacedesk_probe_main.cpp)
target_link_libraries(spacedesk_probe PRIVATE droppix_core)

set(CMAKE_AUTOMOC ON)
set(CMAKE_AUTORCC ON)
find_package(Qt6 QUIET COMPONENTS Widgets Network)
if(Qt6_FOUND)
  add_executable(droppix_gui
    gui/main.cpp
    gui/main_window.cpp
    gui/stats_parser.cpp
    gui/args_builder.cpp
  )
  target_include_directories(droppix_gui PRIVATE gui src third_party/qrcodegen gui/pages ${DROPPIX_VERSION_DIR})
  add_dependencies(droppix_gui droppix_version_gen)
  # Dev/local builds: bake the source tree's web/dist so the GUI can locate + stage the
  # PWA assets (packaged builds ship them under share/droppix/web and ignore this path).
  target_compile_definitions(droppix_gui PRIVATE
      DROPPIX_SOURCE_WEB_DIR="${CMAKE_CURRENT_SOURCE_DIR}/../web/dist")
  target_link_libraries(droppix_gui PRIVATE Qt6::Widgets Qt6::Network)
  target_sources(droppix_gui PRIVATE
    gui/profile_store.cpp
    gui/stream_controller.cpp
    gui/mdns_advertiser.cpp
    gui/mdns_browser.cpp
    gui/process_lifetime.cpp
    gui/tether_scanner.cpp
    gui/adb_transport.cpp
    gui/approved_store.cpp
    gui/cert_manager.cpp
    gui/audio_sink.cpp
    gui/pages/settings_page.cpp
    gui/autostart.cpp
    gui/theme_pref.cpp
    gui/port_alloc.cpp
    gui/session_manager.cpp
    gui/auto_connect.cpp
    gui/aoa_known_store.cpp
    gui/aoa_scanner.cpp
    gui/web_url.cpp
    third_party/qrcodegen/qrcodegen.cpp
    gui/resources.qrc
    src/mdns_browse.cpp
    src/tether_discovery.cpp
    src/aoa_scan.cpp
    src/web_root.cpp
    gui/log_classify.cpp
    gui/log_buffer.cpp
    gui/log_file.cpp
    gui/log_forwarder.cpp
    gui/log_model.cpp
    gui/log_panel.cpp
    gui/server_control.cpp
    gui/lan_ifaces.cpp
    gui/pages/about_page.cpp
    gui/pages/interfaces_page.cpp
    gui/pages/connections_page.cpp
    gui/pages/status_page.cpp
    gui/toggle_switch.cpp
    src/version.cpp
  )
  target_link_libraries(droppix_gui PRIVATE OpenSSL::SSL OpenSSL::Crypto)
else()
  message(STATUS "Qt6 not found; skipping droppix_gui")
endif()

# --- Tests (GoogleTest via FetchContent) ---
# Off for offline/packaged builds (e.g. Flatpak), where FetchContent can't reach the network.
option(DROPPIX_BUILD_TESTS "Build unit tests (needs network for GoogleTest)" ON)
if(DROPPIX_BUILD_TESTS)
include(FetchContent)
FetchContent_Declare(googletest
  GIT_REPOSITORY https://github.com/google/googletest.git
  GIT_TAG v1.15.2
)
set(gtest_force_shared_crt ON CACHE BOOL "" FORCE)
FetchContent_MakeAvailable(googletest)

enable_testing()
add_executable(droppix_tests
  tests/test_smoke.cpp
  tests/test_edid.cpp
  tests/test_virtual_display.cpp
  tests/test_png_writer.cpp
  tests/test_protocol.cpp
  tests/test_software_encoder.cpp
  tests/test_nv12_converter.cpp
  tests/test_test_pattern_source.cpp
  tests/test_transport_server.cpp
  tests/test_socket_cloexec.cpp
  tests/test_socket_channel.cpp
  tests/test_stat_accumulator.cpp
  tests/test_stats_json.cpp
  tests/test_stats_parser.cpp
  tests/test_args_builder.cpp
  tests/test_autostart.cpp
  tests/test_theme_pref.cpp
  tests/test_cvt.cpp
  tests/test_input_map.cpp
  tests/test_mt_slots.cpp
  tests/test_tap_gesture.cpp
  tests/test_touch_gate.cpp
  tests/test_idle_refresh.cpp
  tests/test_monitor_geometry.cpp
  tests/test_orientation.cpp
  tests/test_audio_streamer.cpp
  tests/test_audio_latency.cpp
  tests/test_session_params.cpp
  tests/test_approval.cpp
  tests/test_wake.cpp
  tests/test_tether_discovery.cpp
  tests/test_mdns_browse.cpp
  tests/test_pairing_code.cpp
  tests/test_qr_generator.cpp
  tests/test_audio_sink.cpp
  tests/test_aoa_scan.cpp
  tests/test_desktop_backend.cpp
  tests/test_mutter_state.cpp
  tests/test_input_caps.cpp
  tests/test_sway.cpp
  tests/test_hyprland.cpp
  tests/test_cosmic.cpp
  tests/test_peer_liveness.cpp
  tests/test_encoder_factory.cpp
  tests/test_web_frontend.cpp
  tests/test_web_pin.cpp
  tests/test_signal_setup.cpp
  tests/test_send_backlog.cpp
  tests/test_spacedesk_protocol.cpp
  tests/test_jpeg_stripe_encoder.cpp
  tests/test_keyframe_request.cpp
  tests/test_spacedesk_server.cpp
  tests/test_spacedesk_client.cpp
  tests/test_encoder_reconfigure.cpp
  tests/test_version.cpp
  gui/tests/test_port_alloc.cpp
  gui/stats_parser.cpp
  gui/args_builder.cpp
  gui/autostart.cpp
  gui/theme_pref.cpp
  gui/audio_sink.cpp
  gui/port_alloc.cpp
)
target_include_directories(droppix_tests PRIVATE gui)
target_link_libraries(droppix_tests PRIVATE droppix_core GTest::gtest_main Threads::Threads)
include(GoogleTest)
gtest_discover_tests(droppix_tests)

if(Qt6_FOUND)
  find_package(Qt6 COMPONENTS Test QUIET)
  add_executable(droppix_gui_tests
    gui/tests/test_profile_store.cpp
    gui/profile_store.cpp
    gui/tests/test_approved_store.cpp
    gui/approved_store.cpp
    gui/tests/test_session_manager.cpp
    gui/session_manager.cpp
    gui/port_alloc.cpp
    gui/tests/test_auto_connect.cpp
    gui/auto_connect.cpp
    gui/tests/test_aoa_known_store.cpp
    gui/aoa_known_store.cpp
    gui/tests/test_adb_transport.cpp
  gui/tests/test_aoa_presence.cpp
    gui/adb_transport.cpp
    gui/tests/test_log_classify.cpp
    gui/log_classify.cpp
    gui/tests/test_log_buffer.cpp
    gui/log_buffer.cpp
    gui/tests/test_log_file.cpp
    gui/log_file.cpp
    gui/tests/test_log_forwarder.cpp
    gui/log_forwarder.cpp
    gui/tests/test_log_filter.cpp
    gui/log_model.cpp
    gui/tests/test_server_control.cpp
    gui/server_control.cpp
    gui/tests/test_interface_filter.cpp
    gui/lan_ifaces.cpp
    gui/tests/test_style_theme.cpp
    gui/tests/test_about_page.cpp
    gui/pages/about_page.cpp
    gui/tests/test_settings_page.cpp
    gui/pages/settings_page.cpp
    gui/tests/test_toggle_switch.cpp
    gui/toggle_switch.cpp
    gui/tests/test_cert_manager.cpp
    gui/cert_manager.cpp
    gui/tests/test_process_lifetime.cpp
    gui/process_lifetime.cpp
    gui/autostart.cpp
    src/version.cpp
  )
  target_include_directories(droppix_gui_tests PRIVATE gui src gui/pages ${DROPPIX_VERSION_DIR})
  add_dependencies(droppix_gui_tests droppix_version_gen)
  target_link_libraries(droppix_gui_tests PRIVATE Qt6::Widgets Qt6::Network Qt6::Test GTest::gtest_main OpenSSL::Crypto)
  gtest_discover_tests(droppix_gui_tests)
endif()
endif()  # DROPPIX_BUILD_TESTS
