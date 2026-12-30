# Graph Report - obd2-car-app  (2026-12-30)

## Corpus Check
- 169 files · ~116,282 words
- Verdict: corpus is large enough that graph structure adds value.
- Unclassified: 18 file(s) not represented in the graph (top: .xml 10, .properties 2, (none) 1)

## Summary
- 1803 nodes · 5322 edges · 74 communities (47 shown, 27 thin omitted)
- Extraction: 97% EXTRACTED · 3% INFERRED · 0% AMBIGUOUS · INFERRED: 146 edges (avg confidence: 0.85)
- Token cost: 0 input · 0 output

## Community Hubs (Navigation)
- Abnormal Readings and Modifications
- Adapter Driver and Service Jobs
- Data Decoding Tests
- Shared Screen Parts
- Connection Tests
- Engine Load Estimate
- Garage and Status Colours
- Screen Building Blocks
- App Start and Theme
- Monitor Test Screen
- Connecting and Polling
- Battery Test
- Colours and Contrast
- Reply Parser
- Known Issues
- Car History Storage
- Design Review Workflow
- Garage Screen
- Navigation
- Service Screen
- Reading Codes and Records
- Adapter Discovery
- Link Imports and Wi-Fi
- Fault Code Tests and Database
- Transport Interface
- Trip Charts
- Bluetooth LE Link
- Demo Car
- Judging Readings Tests
- Reading Decode Tests
- History Event Types
- Background Service
- Adapter Errors and Replies
- Classic Bluetooth Link
- Specialist Agents
- Fault Code Model and Tests
- App Control Layer
- Settings and Units
- Dashboard Parts and Colours
- App Features (README)
- Judging Readings
- Reading Registry and Tests
- Health Screens
- Control Unit Protocol Tests
- Navigation and Terminal
- Design Review Steps
- Trip Recorder
- More Menu
- Dashboard Screen
- Build Workflow
- Workflow Steps
- Reading Categories
- Taking Turns on the Adapter
- Gauges and Live Values
- Connect Timeout Tests
- Current Car
- Engine Light Tests
- Live Data Screen
- Trip Logs Screen
- Control Unit Protocol
- History Export Files
- Handbrake Guide
- Service Start and Stop
- Build Triggers
- Mileage Verdicts
- Export and View Model Parts
- Build Script and Downloads
- Vehicle Safety Rules
- Fault Code Screen
- Polling Speed

## God Nodes (most connected - your core abstractions)
1. `ObdViewModel` - 81 edges
2. `ObdRepository` - 75 edges
3. `Elm327` - 54 edges
4. `ConnectionTest` - 51 edges
5. `SectionCard()` - 49 edges
6. `Garage` - 47 edges
7. `ExplainerCard()` - 45 edges
8. `StatusPill()` - 43 edges
9. `DiagnosticLogicTest` - 41 edges
10. `LoadEstimator` - 40 edges

## Surprising Connections (you probably didn't know these)
- `AbnormalReadingMonitor` --implements--> `Unusual Readings`  [INFERRED]
  app/src/main/java/com/rhys/obd2/data/AbnormalReadingMonitor.kt → README.md
- `VehicleInfo` --implements--> `Vehicle Information`  [INFERRED]
  app/src/main/java/com/rhys/obd2/obd/VehicleInfo.kt → README.md
- `DemoTransport` --implements--> `Demo Mode`  [INFERRED]
  app/src/main/java/com/rhys/obd2/transport/DemoTransport.kt → README.md
- `ClassicBtTransport` --implements--> `Classic Bluetooth Adapters`  [INFERRED]
  app/src/main/java/com/rhys/obd2/transport/ClassicBtTransport.kt → README.md
- `Tone` --conceptually_related_to--> `Status Never by Colour Alone`  [INFERRED]
  app/src/main/java/com/rhys/obd2/ui/theme/Tone.kt → .claude/agents/android-accessibility-auditor.md

## Import Cycles
- None detected.

## Hyperedges (group relationships)
- **Evidence Preserved Before Clearing Codes** — readme_read_before_clearing, readme_fault_codes, readme_freeze_frame, readme_diagnostic_report, readme_garage [EXTRACTED 1.00]
- **OpenOBD Specialist Agents** — claude_agents_code_reviewer, claude_agents_vehicle_safety_reviewer, claude_agents_reality_checker, claude_agents_android_app_builder, claude_agents_android_accessibility_auditor [EXTRACTED 1.00]
- **Never Claim What Is Not Known** — claude_agents_android_app_builder_no_unknowable_causes, claude_agents_code_reviewer_false_claims_on_screen, claude_agents_reality_checker_not_yet_checked_on_a_car, claude_agents_vehicle_safety_reviewer_unknown_result_never_success, readme_fault_codes [INFERRED 0.85]

## Communities (74 total, 27 thin omitted)

### Community 0 - "Abnormal Readings and Modifications"
Cohesion: 0.06
Nodes (25): Abnormality, AbnormalReadingMonitor, AbnormalSeverity, EngineContext, Expectation, Wrong, ModifiableComponent, Modification (+17 more)

### Community 1 - "Adapter Driver and Service Jobs"
Cohesion: 0.05
Nodes (13): BatteryState, CarService, NotReady, Outcome, ScanState, Elm327, InitResult, ModuleLink (+5 more)

### Community 2 - "Data Decoding Tests"
Cohesion: 0.06
Nodes (11): Converted, TripLog, TripSeries, VinDetails, AbnormalReadingMonitorTest, Mode06Test, ReadinessTest, TripLogTest (+3 more)

### Community 3 - "Shared Screen Parts"
Cohesion: 0.07
Nodes (11): GalleryEntry, Gallery, Motion, Radius, TouchTarget, EmptyState(), Gauge(), RowIcon() (+3 more)

### Community 5 - "Engine Load Estimate"
Cohesion: 0.11
Nodes (8): LoadEstimator, Confidence, Estimate, LoadAndVoltageTest, LoadEstimatorTest, FAIR, GOOD, LEARNING

### Community 6 - "Garage and Status Colours"
Cohesion: 0.11
Nodes (8): Tone, severityTone(), presentation(), ACCENT, DANGER, INFO, NEUTRAL, WARNING

### Community 8 - "App Start and Theme"
Cohesion: 0.07
Nodes (3): MainActivity, DesignReviewTest, OpenObdTheme()

### Community 9 - "Monitor Test Screen"
Cohesion: 0.40
Nodes (4): format(), MonitorTestScreen(), TestRow(), On-Board Test Results

### Community 10 - "Connecting and Polling"
Cohesion: 0.14
Nodes (5): ObdRepository, LinkTiming, AdapterDevice, deviceSubtitle(), signalLabel()

### Community 11 - "Battery Test"
Cohesion: 0.10
Nodes (15): BatteryTest, Finding, Stage, Verdict, BatteryTestTest, CHARGING, DID_IT_START, DONE (+7 more)

### Community 14 - "Known Issues"
Cohesion: 0.18
Nodes (8): IssueConfidence, KnownIssue, VehicleModel, KnownIssuesTest, KnownIssues, COMMON, WELL_DOCUMENTED, WORTH_CHECKING

### Community 15 - "Car History Storage"
Cohesion: 0.12
Nodes (6): Garage, MileageReading, Vehicle, VehicleHistoryEvent, VehicleInfo, GarageStorageTest

### Community 16 - "Design Review Workflow"
Cohesion: 0.13
Nodes (14): concurrency, cancel-in-progress, group, jobs, render, name, on, push (+6 more)

### Community 17 - "Garage Screen"
Cohesion: 0.16
Nodes (12): DeleteDialog(), ExportDialog(), formatDate(), formatDateTime(), GarageScreen(), HistoryCard(), KnownIssueRow(), ModelOption() (+4 more)

### Community 18 - "Navigation"
Cohesion: 0.09
Nodes (3): Destination, Routes, navigateTop()

### Community 20 - "Service Screen"
Cohesion: 0.16
Nodes (6): batteryPrompt(), BatteryTestCard(), ControlUnitsCard(), ModuleRow(), ServiceScreen(), state()

### Community 21 - "Reading Codes and Records"
Cohesion: 0.11
Nodes (5): CarRecords, ClearResult, DtcSnapshot, FreezeFrame, MonitorTest

### Community 22 - "Adapter Discovery"
Cohesion: 0.09
Nodes (7): DeviceScanner, DeviceRelevance, DeviceScannerTest, ScanCallback, LIKELY, OTHER, PAIRED

### Community 24 - "Fault Code Tests and Database"
Cohesion: 0.07
Nodes (11): DtcSeverity, Entry, DemoVehicleTest, DtcTest, DtcDatabase, CRITICAL, MINOR, MODERATE (+3 more)

### Community 25 - "Transport Interface"
Cohesion: 0.14
Nodes (3): ObdConnectionException, FakeAdapter, ObdTransport

### Community 26 - "Trip Charts"
Cohesion: 0.14
Nodes (7): ChartSeries, ChartLegendRow(), format(), LineChart(), fmt(), formatDuration(), TripDetailScreen()

### Community 31 - "History Event Types"
Cohesion: 0.17
Nodes (12): EventType, ABNORMAL, CODES_CLEARED, CODES_FOUND, COMMS, CONNECTED, MILEAGE, MODIFICATION (+4 more)

### Community 33 - "Adapter Errors and Replies"
Cohesion: 0.12
Nodes (10): ObdError, ObdResult, BAD_RESPONSE, BUS_ERROR, NO_DATA, NOT_CONNECTED, STOPPED, TIMEOUT (+2 more)

### Community 35 - "Specialist Agents"
Cohesion: 0.17
Nodes (10): Finance Tracker Agents, MIT License, The Agency, 2003 Land Rover Freelander Td4, Specialist Agents for OpenOBD, Third-Party Notices, Android Accessibility Auditor Agent, Android App Builder Agent (+2 more)

### Community 36 - "Fault Code Model and Tests"
Cohesion: 0.10
Nodes (14): Dtc, DtcStatus, DtcSystem, Uas, Monitor, Readiness, Mode06, PENDING (+6 more)

### Community 37 - "App Control Layer"
Cohesion: 0.18
Nodes (5): ObdViewModel, ConnectionStatusCard(), ConnectScreen(), DeviceRow(), WifiDialog()

### Community 38 - "Settings and Units"
Cohesion: 0.08
Nodes (16): Connected, Connecting, Failed, Settings, SavedDevice, UnitSystem, AdapterKind, ConnectionState (+8 more)

### Community 39 - "Dashboard Parts and Colours"
Cohesion: 0.17
Nodes (4): ToneColors, color(), colors(), graphic()

### Community 40 - "App Features (README)"
Cohesion: 0.16
Nodes (15): Bluetooth LE Adapters, Classic Bluetooth Adapters, Demo Mode, Diagnostic Report, Emissions Health, Fault Codes, Freeze Frame, Garage (+7 more)

### Community 42 - "Reading Registry and Tests"
Cohesion: 0.06
Nodes (5): OdometerTest, PidLabelTest, SaturatedPidTest, PidRegistry, abbreviate()

### Community 43 - "Health Screens"
Cohesion: 0.14
Nodes (25): Space, ExplainerCard(), InfoRow(), SectionCard(), StatusPill(), CodeLookupScreen(), LookupCard(), OdometerHeader() (+17 more)

### Community 45 - "Navigation and Terminal"
Cohesion: 0.15
Nodes (6): TerminalEntry, OpenObdApp(), SettingsScreen(), ToggleRow(), TerminalScreen(), Terminal

### Community 46 - "Design Review Steps"
Cohesion: 0.15
Nodes (13): steps, id, if, name, run, uses, with, distribution (+5 more)

### Community 49 - "Dashboard Screen"
Cohesion: 0.27
Nodes (7): DashboardScreen(), FaultBanner(), formatDuration(), Metric(), NotConnected(), RecordButton(), TripSummary()

### Community 50 - "Build Workflow"
Cohesion: 0.22
Nodes (6): runs-on, jobs, build, name, permissions, contents

### Community 51 - "Workflow Steps"
Cohesion: 0.14
Nodes (14): steps, id, if, name, run, uses, with, distribution (+6 more)

### Community 52 - "Reading Categories"
Cohesion: 0.15
Nodes (13): PidCategory, AIR, DIESEL, ELECTRICAL, EMISSIONS, ENGINE, FUEL, HYBRID (+5 more)

### Community 54 - "Gauges and Live Values"
Cohesion: 0.11
Nodes (17): Lost, Recovering, Stalled, Waiting, LiveValue, WarningState, Pid, Reading (+9 more)

### Community 55 - "Connect Timeout Tests"
Cohesion: 0.38
Nodes (3): ConnectTimeoutTest, FakeSocket, SocketTimeout

### Community 59 - "Trip Logs Screen"
Cohesion: 0.22
Nodes (5): formatName(), lineCount(), LogsScreen(), share(), sizeLabel()

### Community 60 - "Control Unit Protocol"
Cohesion: 0.22
Nodes (3): Message, Partial, ISO 14229

### Community 62 - "Handbrake Guide"
Cohesion: 0.31
Nodes (3): BrakeGuide, Section, BrakeGuideTest

### Community 64 - "Build Triggers"
Cohesion: 0.33
Nodes (6): on, pull_request, push, workflow_dispatch, branches, tags

### Community 65 - "Mileage Verdicts"
Cohesion: 0.50
Nodes (4): MileageVerdict, CONSISTENT, FIRST, WENT_BACKWARDS

### Community 67 - "Export and View Model Parts"
Cohesion: 0.15
Nodes (5): ExportFormat, shareHistory(), CSV, PDF, TEXT

### Community 70 - "Fault Code Screen"
Cohesion: 0.19
Nodes (5): ClearDialog(), DtcCard(), DtcScreen(), historyDate(), shareReport()

### Community 71 - "Polling Speed"
Cohesion: 0.50
Nodes (4): Pace, BACKGROUND, LIVE, PAUSED

## Ambiguous Edges - Review These
- `Uds.kt` → `OBD-II Only Scope`  [AMBIGUOUS]
  README.md · relation: conceptually_related_to

## Knowledge Gaps
- **105 isolated node(s):** `Connecting`, `Failed`, `Lost`, `Recovering`, `Stalled` (+100 more)
  These have ≤1 connection - possible missing edges or undocumented components. (Counts symbols only; 341 node(s) total have ≤1 connection when file, concept and rationale nodes are included.)
- **27 thin communities (<3 nodes) omitted from report** — run `graphify query` to explore isolated nodes.

## Suggested Questions
_Questions this graph is uniquely positioned to answer:_

- **Why does `ObdRepository` connect `Connecting and Polling` to `Abnormal Readings and Modifications`, `Adapter Driver and Service Jobs`, `Connection Tests`, `Engine Load Estimate`, `Car History Storage`, `App Wiring`, `Reading Codes and Records`, `Link Imports and Wi-Fi`, `Transport Interface`, `Specialist Agents`, `Fault Code Model and Tests`, `App Control Layer`, `Settings and Units`, `Judging Readings`, `Navigation and Terminal`, `Trip Recorder`, `Taking Turns on the Adapter`, `Gauges and Live Values`, `Current Car`, `Live Data Screen`, `Service Start and Stop`, `Applying Modifications`, `Export and View Model Parts`, `Fault Code Screen`, `Polling Speed`?**
  _High betweenness centrality (0.164) - this node is a cross-community bridge._
- **Are the 6 inferred relationships involving `ObdRepository` (e.g. with `CarService` and `TripLogger`) actually correct?**
  _`ObdRepository` has 6 INFERRED edges - model-reasoned connections that need verification._
- **What connects `Connecting`, `Failed`, `Lost` to the rest of the system?**
  _105 weakly-connected nodes found - possible documentation gaps or missing edges._
- **Should `Abnormal Readings and Modifications` be split into smaller, more focused modules?**
  _Cohesion score 0.056371814092953526 - nodes in this community are weakly interconnected._
- **Why does `ObdViewModel` connect `App Control Layer` to `Garage and Status Colours`, `Screen Building Blocks`, `Monitor Test Screen`, `Connecting and Polling`, `Garage Screen`, `Service Screen`, `Reading Codes and Records`, `Dashboard Parts and Colours`, `Health Screens`, `Navigation and Terminal`, `More Menu`, `Dashboard Screen`, `Taking Turns on the Adapter`, `Live Data Screen`, `Trip Logs Screen`, `History Export Files`, `Service Start and Stop`, `Applying Modifications`, `Export and View Model Parts`, `Fault Code Screen`?**
  _High betweenness centrality (0.119) - this node is a cross-community bridge._
- **Should `Adapter Driver and Service Jobs` be split into smaller, more focused modules?**
  _Cohesion score 0.05444978265843056 - nodes in this community are weakly interconnected._

### Low-confidence Hints
_AMBIGUOUS edges — the extractor was unsure. Verify before acting on these._

- **What is the exact relationship between `Uds.kt` and `OBD-II Only Scope`?**
  _Edge tagged AMBIGUOUS (relation: conceptually_related_to) - confidence is low._