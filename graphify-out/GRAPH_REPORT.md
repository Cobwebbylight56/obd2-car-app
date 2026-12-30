# Graph Report - obd2-car-app  (2026-12-30)

## Corpus Check
- 97 files · ~114,836 words
- Verdict: corpus is large enough that graph structure adds value.
- Unclassified: 18 file(s) not represented in the graph (top: .xml 10, .properties 2, (none) 1)

## Summary
- 1747 nodes · 5130 edges · 74 communities (45 shown, 29 thin omitted)
- Extraction: 97% EXTRACTED · 3% INFERRED · 0% AMBIGUOUS · INFERRED: 137 edges (avg confidence: 0.85)
- Token cost: 0 input · 0 output

## Community Hubs (Navigation)
- Abnormal Readings and Modifications
- Adapter Driver and Service Jobs
- Data Decoding Tests
- Shared Screen Components
- Connection Tests
- Engine Load Estimate
- Garage and Fault Code Screens
- Dashboard and Live Screens
- App Start and Design Check
- Connect and Health Screens
- Reading and Judging the Car
- Battery Test
- Colours and Contrast
- Reply Parser
- Known Issues and Export
- Car History Storage
- Design Review Workflow
- App Control Layer
- Navigation
- Service and Settings Screens
- Diagnostic Report
- Adapter Discovery
- Opening and Closing the Link
- Fault Code Tests
- Transport Interface
- Trip Charts
- Bluetooth LE Link
- Demo Car
- Discovery Tests
- Reading Decode Tests
- History Events and Mileage
- Background Service
- Classic Bluetooth Link
- Specialist Agents
- Connecting to an Adapter
- Settings and Units
- Demo Car Tests
- App Features (README)
- Fault Code Database
- Reading Registry
- Health Cards
- Control Unit Protocol Tests
- Reconnecting
- Fault Code Model
- Trip Recorder
- More Menu
- Dashboard Screen
- Build Workflow
- Workflow Steps
- Reading Categories
- Identifying the Car
- Gauges
- Connect Timeout Tests
- Mileage Rollback Tests
- Padding Tests
- Label Tests
- Trip Logs Screen
- Control Unit Protocol
- History Export
- Handbrake Guide
- Service Start and Stop
- Adapter Types
- Reading Values
- Export Formats
- Honest Readings Rules
- Vehicle Safety Rules
- Polling Speed

## God Nodes (most connected - your core abstractions)
1. `ObdRepository` - 97 edges
2. `ObdViewModel` - 82 edges
3. `Elm327` - 51 edges
4. `ConnectionTest` - 51 edges
5. `SectionCard()` - 49 edges
6. `ExplainerCard()` - 45 edges
7. `StatusPill()` - 43 edges
8. `Garage` - 42 edges
9. `DiagnosticLogicTest` - 41 edges
10. `LoadEstimator` - 39 edges

## Surprising Connections (you probably didn't know these)
- `AbnormalReadingMonitor` --implements--> `Unusual Readings`  [INFERRED]
  app/src/main/java/com/rhys/obd2/data/AbnormalReadingMonitor.kt → README.md
- `VehicleInfo` --implements--> `Vehicle Information`  [INFERRED]
  app/src/main/java/com/rhys/obd2/obd/VehicleInfo.kt → README.md
- `ClassicBtTransport` --implements--> `Classic Bluetooth Adapters`  [INFERRED]
  app/src/main/java/com/rhys/obd2/transport/ClassicBtTransport.kt → README.md
- `DemoTransport` --implements--> `Demo Mode`  [INFERRED]
  app/src/main/java/com/rhys/obd2/transport/DemoTransport.kt → README.md
- `WifiTransport` --implements--> `Wi-Fi Adapters`  [INFERRED]
  app/src/main/java/com/rhys/obd2/transport/WifiTransport.kt → README.md

## Import Cycles
- None detected.

## Hyperedges (group relationships)
- **OpenOBD Specialist Agents** — claude_agents_code_reviewer, claude_agents_vehicle_safety_reviewer, claude_agents_reality_checker, claude_agents_android_app_builder, claude_agents_android_accessibility_auditor [EXTRACTED 1.00]
- **Never Claim What Is Not Known** — claude_agents_android_app_builder_no_unknowable_causes, claude_agents_code_reviewer_false_claims_on_screen, claude_agents_reality_checker_not_yet_checked_on_a_car, claude_agents_vehicle_safety_reviewer_unknown_result_never_success, readme_fault_codes [INFERRED 0.85]
- **Evidence Preserved Before Clearing Codes** — readme_read_before_clearing, readme_fault_codes, readme_freeze_frame, readme_diagnostic_report, readme_garage [EXTRACTED 1.00]

## Communities (74 total, 29 thin omitted)

### Community 0 - "Abnormal Readings and Modifications"
Cohesion: 0.07
Nodes (25): Abnormality, AbnormalReadingMonitor, AbnormalSeverity, NOTABLE, SERIOUS, WATCH, EngineContext, Expectation (+17 more)

### Community 1 - "Adapter Driver and Service Jobs"
Cohesion: 0.05
Nodes (23): BatteryState, CarService, NotReady, Outcome, ScanState, Elm327, InitResult, ModuleLink (+15 more)

### Community 2 - "Data Decoding Tests"
Cohesion: 0.05
Nodes (15): Units, Converted, TripLog, TripSeries, Mode06, Uas, VinDetails, AbnormalReadingMonitorTest (+7 more)

### Community 3 - "Shared Screen Components"
Cohesion: 0.08
Nodes (18): EmptyState(), ExplainerCard(), Gauge(), RowIcon(), ScreenHeader(), SectionCard(), Sparkline(), StatusPill() (+10 more)

### Community 5 - "Engine Load Estimate"
Cohesion: 0.11
Nodes (8): LoadEstimator, Confidence, FAIR, GOOD, LEARNING, Estimate, LoadAndVoltageTest, LoadEstimatorTest

### Community 6 - "Garage and Fault Code Screens"
Cohesion: 0.07
Nodes (19): InfoRow(), ClearDialog(), DtcCard(), DtcScreen(), FreezeFrameCard(), historyDate(), severityTone(), shareReport() (+11 more)

### Community 7 - "Dashboard and Live Screens"
Cohesion: 0.08
Nodes (6): DesignLabScreen(), LiveDataScreen(), LiveRow(), QuickCommand, Motion, Radius

### Community 8 - "App Start and Design Check"
Cohesion: 0.07
Nodes (3): MainActivity, OpenObdTheme(), DesignReviewTest

### Community 9 - "Connect and Health Screens"
Cohesion: 0.09
Nodes (6): ConnectionState, Disconnected, format(), MonitorTestScreen(), TestRow(), color()

### Community 10 - "Reading and Judging the Car"
Cohesion: 0.10
Nodes (5): LiveValue, ObdRepository, ClearResult, LinkTiming, WarningState

### Community 11 - "Battery Test"
Cohesion: 0.09
Nodes (15): BatteryTest, Finding, Stage, CHARGING, DID_IT_START, DONE, ENGINE_ALREADY_RUNNING, RESTING (+7 more)

### Community 12 - "Colours and Contrast"
Cohesion: 0.11
Nodes (5): StatusColors, colors(), graphic(), ToneColors, ContrastTest

### Community 14 - "Known Issues and Export"
Cohesion: 0.10
Nodes (8): IssueConfidence, COMMON, WELL_DOCUMENTED, WORTH_CHECKING, KnownIssue, KnownIssues, VehicleModel, KnownIssuesTest

### Community 15 - "Car History Storage"
Cohesion: 0.17
Nodes (3): Garage, VehicleHistoryEvent, GarageStorageTest

### Community 16 - "Design Review Workflow"
Cohesion: 0.07
Nodes (27): concurrency, cancel-in-progress, group, jobs, render, name, on, push (+19 more)

### Community 17 - "App Control Layer"
Cohesion: 0.10
Nodes (8): ObdViewModel, DeleteDialog(), ExportDialog(), formatDate(), GarageScreen(), ModelOption(), ModelPickerDialog(), VehicleRow()

### Community 18 - "Navigation"
Cohesion: 0.08
Nodes (6): Destination, navigateTop(), OpenObdApp(), TerminalEntry, TerminalScreen(), Terminal

### Community 20 - "Service and Settings Screens"
Cohesion: 0.13
Nodes (7): CodeLookupScreen(), LookupCard(), batteryPrompt(), ModuleRow(), state(), SettingsScreen(), ToggleRow()

### Community 21 - "Diagnostic Report"
Cohesion: 0.16
Nodes (7): DiagnosticReport, DtcSnapshot, FreezeFrame, MonitorTest, Monitor, Readiness, Emissions Health

### Community 23 - "Opening and Closing the Link"
Cohesion: 0.11
Nodes (3): Connecting, Failed, WifiTransport

### Community 25 - "Transport Interface"
Cohesion: 0.14
Nodes (3): ObdConnectionException, ObdTransport, FakeAdapter

### Community 26 - "Trip Charts"
Cohesion: 0.16
Nodes (7): ChartLegendRow(), ChartSeries, format(), LineChart(), fmt(), formatDuration(), TripDetailScreen()

### Community 29 - "Discovery Tests"
Cohesion: 0.20
Nodes (5): DeviceRelevance, LIKELY, OTHER, PAIRED, DeviceScannerTest

### Community 31 - "History Events and Mileage"
Cohesion: 0.10
Nodes (17): EventType, ABNORMAL, CODES_CLEARED, CODES_FOUND, COMMS, CONNECTED, MILEAGE, MODIFICATION (+9 more)

### Community 35 - "Specialist Agents"
Cohesion: 0.17
Nodes (11): TouchTarget, Specialist Agents for OpenOBD, Finance Tracker Agents, Third-Party Notices, MIT License, The Agency, Android Accessibility Auditor Agent, Android App Builder Agent (+3 more)

### Community 37 - "Connecting to an Adapter"
Cohesion: 0.20
Nodes (7): AdapterDevice, ConnectionStatusCard(), ConnectScreen(), DeviceRow(), deviceSubtitle(), signalLabel(), WifiDialog()

### Community 38 - "Settings and Units"
Cohesion: 0.13
Nodes (5): Settings, UnitSystem, IMPERIAL, METRIC, UK

### Community 40 - "App Features (README)"
Cohesion: 0.15
Nodes (15): Bluetooth LE Adapters, Classic Bluetooth Adapters, Demo Mode, Diagnostic Report, Fault Codes, Freeze Frame, Garage, Live Data (+7 more)

### Community 41 - "Fault Code Database"
Cohesion: 0.16
Nodes (9): DtcSeverity, CRITICAL, MINOR, MODERATE, SERIOUS, UNKNOWN, DtcDatabase, Entry (+1 more)

### Community 43 - "Health Cards"
Cohesion: 0.21
Nodes (10): FindingRow(), GroupLabel(), humanDuration(), LiveFindingsCard(), tone(), WarningLightsCard(), DriveStep(), MonitorRow() (+2 more)

### Community 45 - "Reconnecting"
Cohesion: 0.16
Nodes (9): LinkState, Idle, Live, Lost, Recovering, Stalled, Waiting, LinkStatusCard() (+1 more)

### Community 46 - "Fault Code Model"
Cohesion: 0.20
Nodes (10): Dtc, DtcStatus, PENDING, PERMANENT, STORED, DtcSystem, BODY, CHASSIS (+2 more)

### Community 48 - "More Menu"
Cohesion: 0.17
Nodes (3): Routes, MenuRow(), MoreScreen()

### Community 49 - "Dashboard Screen"
Cohesion: 0.20
Nodes (7): DashboardScreen(), FaultBanner(), formatDuration(), Metric(), NotConnected(), RecordButton(), TripSummary()

### Community 50 - "Build Workflow"
Cohesion: 0.14
Nodes (12): runs-on, jobs, build, name, on, pull_request, push, workflow_dispatch (+4 more)

### Community 51 - "Workflow Steps"
Cohesion: 0.14
Nodes (14): steps, id, if, name, run, uses, with, distribution (+6 more)

### Community 52 - "Reading Categories"
Cohesion: 0.15
Nodes (13): PidCategory, AIR, DIESEL, ELECTRICAL, EMISSIONS, ENGINE, FUEL, HYBRID (+5 more)

### Community 54 - "Gauges"
Cohesion: 0.23
Nodes (7): Pid, coldAnchor(), gaugeMax(), gaugeMin(), GaugeTile(), optimalRange(), thresholds()

### Community 55 - "Connect Timeout Tests"
Cohesion: 0.44
Nodes (3): ConnectTimeoutTest, FakeSocket, SocketTimeout

### Community 59 - "Trip Logs Screen"
Cohesion: 0.27
Nodes (5): formatName(), lineCount(), LogsScreen(), share(), sizeLabel()

### Community 60 - "Control Unit Protocol"
Cohesion: 0.22
Nodes (3): Message, Partial, ISO 14229

### Community 62 - "Handbrake Guide"
Cohesion: 0.31
Nodes (3): BrakeGuide, Section, BrakeGuideTest

### Community 65 - "Adapter Types"
Cohesion: 0.29
Nodes (7): Connected, SavedDevice, AdapterKind, BLE, CLASSIC_BLUETOOTH, DEMO, WIFI

### Community 67 - "Export Formats"
Cohesion: 0.29
Nodes (5): ExportFormat, CSV, PDF, TEXT, shareHistory()

### Community 71 - "Polling Speed"
Cohesion: 0.50
Nodes (4): Pace, BACKGROUND, LIVE, PAUSED

## Ambiguous Edges - Review These
- `Uds.kt` → `OBD-II Only Scope`  [AMBIGUOUS]
  README.md · relation: conceptually_related_to

## Knowledge Gaps
- **99 isolated node(s):** `WATCH`, `NOTABLE`, `SERIOUS`, `Fine`, `NotNow` (+94 more)
  These have ≤1 connection - possible missing edges or undocumented components. (Counts symbols only; 334 node(s) total have ≤1 connection when file, concept and rationale nodes are included.)
- **29 thin communities (<3 nodes) omitted from report** — run `graphify query` to explore isolated nodes.

## Suggested Questions
_Questions this graph is uniquely positioned to answer:_

- **Why does `ObdRepository` connect `Reading and Judging the Car` to `Abnormal Readings and Modifications`, `Adapter Driver and Service Jobs`, `Connection Tests`, `Engine Load Estimate`, `Connect and Health Screens`, `Car History Storage`, `App Control Layer`, `App Wiring and Demo Car`, `Diagnostic Report`, `Opening and Closing the Link`, `Transport Interface`, `Repository Plumbing`, `Specialist Agents`, `Shared Test Helpers`, `Connecting to an Adapter`, `Settings and Units`, `Reconnecting`, `Fault Code Model`, `Trip Recorder`, `Identifying the Car`, `History Export`, `Service Start and Stop`, `View Model Plumbing`, `Reading Values`, `Applying Modifications`, `Polling Speed`?**
  _High betweenness centrality (0.221) - this node is a cross-community bridge._
- **Are the 4 inferred relationships involving `ObdRepository` (e.g. with `AbnormalReadingMonitor` and `CarService`) actually correct?**
  _`ObdRepository` has 4 INFERRED edges - model-reasoned connections that need verification._
- **What connects `WATCH`, `NOTABLE`, `SERIOUS` to the rest of the system?**
  _99 weakly-connected nodes found - possible documentation gaps or missing edges._
- **Should `Abnormal Readings and Modifications` be split into smaller, more focused modules?**
  _Cohesion score 0.06707070707070707 - nodes in this community are weakly interconnected._
- **Why does `ObdViewModel` connect `App Control Layer` to `Shared Screen Components`, `Garage and Fault Code Screens`, `Dashboard and Live Screens`, `Connect and Health Screens`, `Reading and Judging the Car`, `Navigation`, `Service and Settings Screens`, `Diagnostic Report`, `Adapter Discovery`, `Connecting to an Adapter`, `Health Cards`, `Reconnecting`, `More Menu`, `Dashboard Screen`, `Trip Logs Screen`, `History Export`, `Service Start and Stop`, `View Model Plumbing`?**
  _High betweenness centrality (0.089) - this node is a cross-community bridge._
- **Should `Adapter Driver and Service Jobs` be split into smaller, more focused modules?**
  _Cohesion score 0.0528555431131019 - nodes in this community are weakly interconnected._

### Low-confidence Hints
_AMBIGUOUS edges — the extractor was unsure. Verify before acting on these._

- **What is the exact relationship between `Uds.kt` and `OBD-II Only Scope`?**
  _Edge tagged AMBIGUOUS (relation: conceptually_related_to) - confidence is low._