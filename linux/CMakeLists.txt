cmake_minimum_required(VERSION 3.22)
project(openmcx-client VERSION 2.0.0 LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# The client links the protocol libraries of the server repository (mcx_sip,
# mcx_core, mcx_keying), built here from an openmcs-server checkout (the sibling repository by default).
set(OPENMCX_SERVER_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../openmcs-server" CACHE PATH "openmcs-server checkout")
if(NOT EXISTS "${OPENMCX_SERVER_DIR}/src/sip/sip_engine.cpp")
    message(FATAL_ERROR "No openmcs-server checkout at ${OPENMCX_SERVER_DIR}; pass -DOPENMCX_SERVER_DIR=<path>")
endif()
set(BUILD_TESTING OFF CACHE BOOL "Build the openmcs-server unit tests" FORCE)
add_subdirectory("${OPENMCX_SERVER_DIR}" openmcx-server EXCLUDE_FROM_ALL)

# The MC client: one program for all three services (a UE runs MCPTT, MCVideo and MCData), one class declared in
# src/client/core/client.hpp, whose member functions are defined one topic per file: the shared core, then the
# MCPTT, MCVideo and MCData parts.
add_executable(mcx-client
    # core
    src/client/core/activation.cpp
    src/client/core/client.cpp
    src/client/core/commands.cpp
    src/client/core/group_management.cpp
    src/client/core/ue_configuration.cpp
    src/client/core/group_selection.cpp
    src/client/core/location.cpp
    src/client/core/log_off.cpp
    src/client/core/reg_event.cpp
    src/client/core/main.cpp
    src/client/core/protected_call.cpp
    src/client/core/seal_location.cpp
    src/client/core/settings_affiliation.cpp
    src/client/core/sip_dispatch.cpp
    src/client/core/tokens.cpp
    src/client/core/transport_key_config.cpp
    src/client/core/xml_protection.cpp
    # mcptt
    src/client/mcptt/adhoc.cpp
    src/client/mcptt/call_media.cpp
    src/client/mcptt/call_suspension.cpp
    src/client/mcptt/functional_alias.cpp
    src/client/mcptt/incoming_calls.cpp
    src/client/mcptt/live_audio.cpp
    src/client/mcptt/multicast.cpp
    src/client/core/mbms.cpp
    src/client/mcptt/priority.cpp
    src/client/mcptt/pre_established.cpp
    src/client/mcptt/private_call.cpp
    src/client/mcptt/private_services.cpp
    src/client/mcptt/regroup.cpp
    src/client/mcptt/service.cpp
    src/client/mcptt/speech_capture.cpp
    # mcvideo
    src/client/mcvideo/call.cpp
    src/client/mcvideo/functional_alias.cpp
    src/client/mcptt/location_rules.cpp
    src/client/mcdata/location_rules.cpp
    src/client/mcvideo/location_rules.cpp
    src/client/mcvideo/group_selection.cpp
    src/client/mcvideo/live_video.cpp
    src/client/mcvideo/location.cpp
    src/client/mcvideo/service.cpp
    src/client/mcvideo/settings_affiliation.cpp
    src/client/mcvideo/session.cpp
    src/client/mcvideo/multicast.cpp
    src/client/mcvideo/pre_established.cpp
    # mcdata
    src/client/mcdata/alert.cpp
    src/client/mcdata/dispatch.cpp
    src/client/mcdata/file_distribution.cpp
    src/client/mcdata/ipconn.cpp
    src/client/mcdata/media.cpp
    src/client/mcdata/media_session.cpp
    src/client/mcdata/message_store.cpp
    src/client/mcdata/pre_established.cpp
    src/client/mcdata/priority.cpp
    src/client/mcdata/protection.cpp
    src/client/mcdata/release.cpp
    src/client/mcdata/service.cpp
    src/client/mcdata/settings_affiliation.cpp)
target_include_directories(mcx-client PRIVATE src/client/core)
target_compile_options(mcx-client PRIVATE -Wall -Wextra -Wpedantic)
# Link-time optimisation: the split into files must not cost the inlining the single file had.
set_target_properties(mcx-client PROPERTIES INTERPROCEDURAL_OPTIMIZATION ON)
target_link_libraries(mcx-client PRIVATE mcx_sip)

# Unit tests of the client's stateless rules (src/client/core/client_rules.hpp); the lab scenarios of openmcs-server cover
# the client's behaviour.
enable_testing()
# client_test(<name> "<what it checks>" [MAY_SKIP] [ARGS <argument>...]): the program test_<name> as the ctest test
# "<name>: <what it checks>", so that each line of ctest's output says what was tested; ctest -R <name> selects it.
# MAY_SKIP: exit code 77 counts as skipped.
function(client_test name about)
    cmake_parse_arguments(PARSE_ARGV 2 arg "MAY_SKIP" "" "ARGS")
    add_test(NAME "${name}: ${about}" COMMAND test_${name} ${arg_ARGS})
    if(arg_MAY_SKIP)
        set_tests_properties("${name}: ${about}" PROPERTIES SKIP_RETURN_CODE 77)
    endif()
endfunction()
add_executable(test_client_rules tests/test_client_rules.cpp)
target_include_directories(test_client_rules PRIVATE src/client/core)
target_compile_options(test_client_rules PRIVATE -Wall -Wextra -Wpedantic)
client_test(client_rules "rules that need no client state (priorities, tokens, floor, affiliation, locations)")

# The background job of the sign-in (src/client/core/handoff.hpp).
find_package(Threads REQUIRED)
add_executable(test_handoff tests/test_handoff.cpp)
target_include_directories(test_handoff PRIVATE src/client/core)
target_compile_options(test_handoff PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_handoff PRIVATE Threads::Threads)
client_test(handoff "sign-in work runs in the background while the client keeps running")

# The client's floor control SRTCP under openmcs-server's ProtectedCall: re-key in a call, the server's SSRC.
add_executable(test_floor_ssrc tests/test_floor_ssrc.cpp)
target_include_directories(test_floor_ssrc PRIVATE src/client/core)
target_compile_options(test_floor_ssrc PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_floor_ssrc PRIVATE mcx_core)
client_test(floor_ssrc "floor control encryption continues after a key change during a call" MAY_SKIP)

# Group media SRTP across a GMK re-key in a call (TS 33.180 clauses 5.7.1 and 7.4.2): received packets opened under
# the GMK their MKI names, under openmcs-server's ProtectedCall.
add_executable(test_group_rekey tests/test_group_rekey.cpp)
target_compile_options(test_group_rekey PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_group_rekey PRIVATE mcx_core)
client_test(group_rekey "group call audio still decrypts while the group key changes")

# The checks of a received GMK (TS 33.180 clause 5.7.2) and of an ID token (annex B.11.1), as the client has them from
# openmcs-server: the first with a stub KMS in place of HttpClient.
add_executable(test_group_key_receipt tests/test_group_key_receipt.cpp ${OPENMCX_SERVER_DIR}/src/security/key_client.cpp)
target_compile_options(test_group_key_receipt PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_group_key_receipt PRIVATE mcx_keying mcx_core)
client_test(group_key_receipt "a received group key is checked before it is kept")
add_executable(test_id_token tests/test_id_token.cpp)
target_compile_options(test_id_token PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_id_token PRIVATE mcx_core)
client_test(id_token "the ID token of a sign-in or refresh is validated")

# The gate of required XML protection (src/client/core/xml_gate.hpp): no message under it without the service's CSK.
add_executable(test_xml_gate tests/test_xml_gate.cpp)
target_include_directories(test_xml_gate PRIVATE src/client/core)
target_compile_options(test_xml_gate PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_xml_gate PRIVATE mcx_core)
client_test(xml_gate "no message that needs XML protection is sent without a valid key")

# The pre-provisioned TrK and InK of each MC service user (src/client/core/transport_key_config.hpp).
add_executable(test_transport_key_config tests/test_transport_key_config.cpp src/client/core/transport_key_config.cpp)
target_include_directories(test_transport_key_config PRIVATE src/client/core)
target_compile_options(test_transport_key_config PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_transport_key_config PRIVATE mcx_core)
client_test(transport_key_config "each user gets only their own pre-provisioned transport keys")

# The MCPTT XML protection profile (src/client/core/bodies.hpp): the functional alias elements encrypted.
add_executable(test_mcptt_xml_profile tests/test_mcptt_xml_profile.cpp)
target_include_directories(test_mcptt_xml_profile PRIVATE src/client/core)
target_compile_options(test_mcptt_xml_profile PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_mcptt_xml_profile PRIVATE mcx_core)
client_test(mcptt_xml_profile "functional aliases in MCPTT messages are encrypted and decrypt again")

# Every XML body the MCPTT client builds (src/client/core/bodies.hpp and the protocol library), validated against its
# schema: TS 24.379 annex F and the schemas it builds on, vendored in tests/schemas from the conformance suite.
add_executable(test_xml_schemas tests/test_xml_schemas.cpp)
target_include_directories(test_xml_schemas PRIVATE src/client/core)
target_compile_options(test_xml_schemas PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_xml_schemas PRIVATE mcx_core)
client_test(xml_schemas
    "every XML body the MCPTT and MCVideo client builds matches its schema"
    ARGS ${CMAKE_CURRENT_SOURCE_DIR}/tests/schemas)

# The SIP REFER requests of an ad hoc group call over a pre-established session (src/client/core/adhoc_refer.hpp; TS
# 24.379 clauses 17.2.2.2.1, 17.2.3.2.1, 17.2.5.2.1), read back with the protocol library's REFER parser.
add_executable(test_adhoc_refer tests/test_adhoc_refer.cpp)
target_include_directories(test_adhoc_refer PRIVATE src/client/core)
target_compile_options(test_adhoc_refer PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_adhoc_refer PRIVATE mcx_core)
client_test(adhoc_refer "MCPTT ad hoc group call set up, released and rejoined over a pre-established session")

# The MCPTT client's internal states and cached data that no capture shows (TS 24.379 clauses 6.2.8.1.18, 6.2.8.1.22,
# 6.2.8.1.23, 6.2.8.1.25, 6.2.8.1.26, 11.1.6.2.2.5, 17.2.2.2.1), through the rules of src/client/core/client_rules.hpp.
add_executable(test_internal_states tests/test_internal_states.cpp)
target_include_directories(test_internal_states PRIVATE src/client/core)
target_compile_options(test_internal_states PRIVATE -Wall -Wextra -Wpedantic)
client_test(internal_states "MCPTT emergency, ad hoc call and ambient listening states not visible on the network")

# Unit tests that drive the Client itself (its TS 24.379 states, stored data and timers; docs/STEP4_UNIT_TESTS.md):
# the client's own sources, compiled unchanged into a library, linked with the recording SIP engine stand-in of
# tests/fake_sip_engine.cpp in place of openmcs-server's SipEngine (and with the parts of mcx_sip the client uses
# that are not the engine).
get_target_property(MCX_CLIENT_SOURCES mcx-client SOURCES)
list(REMOVE_ITEM MCX_CLIENT_SOURCES src/client/core/main.cpp)
add_library(mcx_client_under_test STATIC ${MCX_CLIENT_SOURCES})
target_include_directories(mcx_client_under_test PUBLIC src/client/core)
target_link_libraries(mcx_client_under_test PUBLIC mcx_core mcx_keying mcx_ims_aka)
add_library(mcx_sip_without_engine STATIC
    ${OPENMCX_SERVER_DIR}/src/media/ice.cpp ${OPENMCX_SERVER_DIR}/src/media/stun.cpp
    ${OPENMCX_SERVER_DIR}/src/sip_common/sip_common.cpp ${OPENMCX_SERVER_DIR}/src/common/runtime.cpp
    ${OPENMCX_SERVER_DIR}/src/common/multicast.cpp ${OPENMCX_SERVER_DIR}/src/security/key_client.cpp
    ${OPENMCX_SERVER_DIR}/src/security/xfrm.cpp tests/fake_sip_engine.cpp)
target_include_directories(mcx_sip_without_engine PRIVATE ${OPENMCX_SERVER_DIR}/src/sip_common
    ${OPENMCX_SERVER_DIR}/src/media)
target_link_libraries(mcx_sip_without_engine PUBLIC mcx_core mcx_keying mcx_ims_aka)
set(about_access_ended "keys and tokens are removed when the user's access ends")
set(about_emergency_states "MCPTT emergency, imminent peril and emergency alert states")
set(about_private_states "MCPTT private calls (emergency, call-back, ambient listening, transfer, forwarding)")
set(about_group_states "MCPTT group, ad hoc and remotely started calls, regroups and group selection")
set(about_rest_states "MCPTT service settings, affiliation, functional alias and location reports")
set(about_presession_24380 "MCPTT calls set up and ended over a pre-established session")
set(about_floor_24380 "MCPTT push-to-talk floor requests, states and timers")
set(about_ue_configuration "settings applied from the UE and service configuration documents")
set(about_configuration_creation "a configuration document is created and the server's answer handled")
foreach(feature access_ended emergency_states private_states group_states rest_states presession_24380 floor_24380
        ue_configuration configuration_creation)
    add_executable(test_${feature} tests/test_${feature}.cpp)
    target_compile_options(test_${feature} PRIVATE -Wall -Wextra -Wpedantic)
    target_link_libraries(test_${feature} PRIVATE mcx_client_under_test mcx_sip_without_engine mcx_client_under_test
        Threads::Threads)
    client_test(${feature} "${about_${feature}}" MAY_SKIP)
endforeach()
# TS 24.379 clause 12.1.1.1 p1 and TS 24.281 clause 11.2.1.1 p1: no emergency alert on a preconfigured-use-only group.
add_executable(test_alert_preconfigured tests/test_alert_preconfigured.cpp)
target_compile_options(test_alert_preconfigured PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_alert_preconfigured PRIVATE mcx_client_under_test mcx_sip_without_engine
    mcx_client_under_test Threads::Threads)
client_test(alert_preconfigured "no emergency alert on a group reserved for preconfigured use")
# The MCVideo client's priority states (TS 24.281 annex G: MVEG, MVEGC, MVIG, MVIGC, MVEPP, MVEPC, MVEA, MVPEA, the ad
# hoc group states and AH-MEA) and the procedures that set and read them (clauses 6.2.8, 9.2, 10.2.2.2, 11.2.1, 12.1A.1,
# 22.2.2.1.2).
add_executable(test_mcvideo_states tests/test_mcvideo_states.cpp)
target_compile_options(test_mcvideo_states PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_mcvideo_states PRIVATE mcx_client_under_test mcx_sip_without_engine mcx_client_under_test
    Threads::Threads)
client_test(mcvideo_states "MCVideo emergency, imminent peril and alert states" MAY_SKIP)
# TS 24.281 MCVideo call and request procedures that are not about the priority states: the profile rights checked
# before sending (clauses 15.2.1.1, 20.4.2.1), the remote change of the selected group (9.2.4.2.1 steps 1) and 1A)),
# the busy rejection (9.2.1.2.1.2, 9.2.2.2.1.6, 15.2.1.2), Priv-Answer-Mode "Manual" (10.2.2.2.2), the functional
# alias in the alerts (11.2.1, 12.1A.1) and the hidden ambient viewing call of the viewed-to user (15.2.1).
add_executable(test_mcvideo_calls tests/test_mcvideo_calls.cpp)
target_compile_options(test_mcvideo_calls PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_mcvideo_calls PRIVATE mcx_client_under_test mcx_sip_without_engine mcx_client_under_test
    Threads::Threads)
client_test(mcvideo_calls "MCVideo call rights, busy rejection, manual answer and remote group selection")
# TS 24.281 (MCVideo): the client's stored data, caches, timers and key handling of the internal rows of
# docs/mcvideo/TRIAGE_24281.csv (location, functional alias, regroups, settings, affiliation, group dynamic data,
# remote group selection, alert states, ambient viewing, MIKEY-SAKKE).
add_executable(test_mcvideo_internal tests/test_mcvideo_internal.cpp)
target_compile_options(test_mcvideo_internal PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_mcvideo_internal PRIVATE mcx_client_under_test mcx_sip_without_engine
    mcx_client_under_test Threads::Threads)
client_test(mcvideo_internal "MCVideo location, aliases, regroups, affiliation, stored data and keys")
# TS 24.281 calls over the MCVideo pre-established session (clauses 6.2.3.1.1 6) and 9), 6.2.5.2, 6.2.8.1.24, 15.2.2,
# 22.2.2.2, 22.2.3.2.1, 22.2.4.2.1, 22.2.5.2.1; mcvideo/pre_established.cpp).
add_executable(test_mcvideo_presession tests/test_mcvideo_presession.cpp)
target_compile_options(test_mcvideo_presession PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_mcvideo_presession PRIVATE mcx_client_under_test mcx_sip_without_engine
    mcx_client_under_test Threads::Threads)
client_test(mcvideo_presession "MCVideo ambient viewing and ad hoc calls over a pre-established session")
# TS 24.282 (MCData): the client's handling that a capture alone does not pin down, e.g. the KMS Redirect Response to
# a one-to-one media plane request after the engine has ended its dialog (clauses 9.2.3.2.4, 9.2.4.2.4 with TS 33.180
# clause 5.2.8.2.5).
add_executable(test_mcdata_24282 tests/test_mcdata_24282.cpp)
target_compile_options(test_mcdata_24282 PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_mcdata_24282 PRIVATE mcx_client_under_test mcx_sip_without_engine
    mcx_client_under_test Threads::Threads)
client_test(mcdata_24282 "MCData requests redirected to another key server and other special cases")
# TS 24.582 clauses 6.1.1.2.1 2.b, 6.1.1.3.1 2., 6.1.2.2.1 2.b, 7.1.2.1 2)b) and 12.1 with RFC 6135, RFC 4145 and RFC 4975
# sections 5.4, 7.3 and 14: the MCData client as the passive MSRP endpoint (on demand, the pre-established session,
# msrps as the TLS server).
add_executable(test_mcdata_msrp_passive tests/test_mcdata_msrp_passive.cpp)
target_compile_options(test_mcdata_msrp_passive PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_mcdata_msrp_passive PRIVATE mcx_client_under_test mcx_sip_without_engine
    mcx_client_under_test Threads::Threads)
client_test(mcdata_msrp_passive "MCData messages and files received when the other side opens the connection")
# TS 24.282 / TS 24.582 (MCData): the client's state machines (annex G), conversation threads, timers and stored data,
# and the faults of TS 24.282 step 6 package 1.
add_executable(test_mcdata_states tests/test_mcdata_states.cpp)
target_compile_options(test_mcdata_states PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_mcdata_states PRIVATE mcx_client_under_test mcx_sip_without_engine
    mcx_client_under_test Threads::Threads)
client_test(mcdata_states "MCData emergency states, conversations, timers and regroups")
# TS 24.581 clause 9: the MCVideo transmission control messages the client sends, encoded octet by octet, the ones it
# receives decoded field by field, and the receiver rules of clause 9.1.4 (the codec of openmcs-server
# src/media/transmission.cpp).
add_executable(test_mcvideo_tc_codec tests/test_mcvideo_tc_codec.cpp)
target_compile_options(test_mcvideo_tc_codec PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_mcvideo_tc_codec PRIVATE mcx_core)
client_test(mcvideo_tc_codec "MCVideo transmission control messages encoded and decoded byte by byte")
# TS 24.282 clause 15: the MCData signalling and payload messages the client sends, encoded octet by octet against the
# tables of clause 15.1 and the IE codings of clause 15.2, the ones it receives decoded field by field, and the receiver
# rules (unknown IEs skipped, TS 24.379 annex I.2.2.7 and I.2.2.8; reserved values, clause 15.2.1; the codec of
# openmcs-server src/protocol/mcdata.cpp).
add_executable(test_mcdata_codec tests/test_mcdata_codec.cpp)
target_include_directories(test_mcdata_codec PRIVATE src/client/core)
target_compile_options(test_mcdata_codec PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_mcdata_codec PRIVATE mcx_core)
client_test(mcdata_codec "MCData messages encoded and decoded byte by byte")
# TS 24.581 clauses 6.2.4 and 6.2.5: the MCVideo transmission participant as the client runs it (the basic transmission
# control machine, the reception control machines, T100 to T104 and C100 to C104 on a test clock, the messages with
# no procedure in the state discarded), the control channel SSRC's uniqueness (clauses 4.3.3.1, 14.2.7, 14.3.9) and
# TS 24.281 clause 22.2.2.1.1 p4 1).
add_executable(test_mcvideo_24581 tests/test_mcvideo_24581.cpp)
target_compile_options(test_mcvideo_24581 PRIVATE -Wall -Wextra -Wpedantic)
target_link_libraries(test_mcvideo_24581 PRIVATE mcx_client_under_test mcx_sip_without_engine
    mcx_client_under_test Threads::Threads)
client_test(mcvideo_24581 "MCVideo transmission and reception control, states and timers")
