#!/usr/bin/env python3
"""D assembly probe: registration placement, manual/automatic owner, read-only UI/CLI.
Source shape is not runtime proof: the companion JVM assembly harness executes the real Host.
"""
import re,sys
from pathlib import Path
R=Path(sys.argv[1] if len(sys.argv)>1 else '.')
A=R/'src/android/app/src/main/java/com/rikkaminis/app'
errors=[]; checks=0

def need(ok,msg):
    global checks
    checks+=1
    if not ok: errors.append(msg)

def code(text):
    # Keep offsets and string literals for binding checks; remove comments only.
    return re.sub(r'/\*.*?\*/|//[^\n]*',lambda m:' '*(len(m[0])),text,flags=re.S)

def text(path): return (A/path).read_text()
app=text('MinisApp.kt');host=text('workspace/MemoryMaintenanceHost.kt')
manual=text('ui/chat/ChatPromptAndTools.kt');ui=text('ui/settings/MemoryManagementScreen.kt')
config=text('config/ConfigBuiltins.kt');co=text('workspace/MemoryMaintenanceCoordinator.kt')
capp=code(app);ch=code(host);cc=code(co)
need(capp.count('MemoryMaintenanceHost.install(')==1,'app must install exactly once')
pos=capp.index('MemoryMaintenanceHost.install(') if 'MemoryMaintenanceHost.install(' in capp else 0
need(all(capp.find(x)<pos and 'return' in capp[capp.find(x):pos] for x in
    ['if (ACRA.isACRASenderServiceProcess())','if (isModelServiceProcess())','if (isToolServiceProcess())']),
    'worker/reporter early-return must precede owner install')
manifest=(R/'src/android/app/src/main/AndroidManifest.xml').read_text()
need('android:name=".MinisApp"' in manifest,'Manifest must bind the Application')
need('android:process=":modelservice"' in manifest and 'android:process=":toolservice"' in manifest,
     'real worker process bindings must remain')
need('MAINTENANCE_MIN_GAP_MS' not in capp and 'MemoryMaintenanceHost.runner' not in capp,
     'app must not throttle pseudo-timer or construct a second runner')
need('onActivityResumed' in capp and 'runMemoryMaintenanceIfDue()' in capp and
     'MemoryMaintenanceHost.setForeground(false)' in capp,'lifecycle must set foreground and background')
need('MemoryMaintenanceHost.noteDailyLogWritten()' in capp,'daily write registration disconnected')
need('ACTION_TIME_CHANGED' in capp and 'ACTION_DATE_CHANGED' in capp,'clock/midnight changes disconnected')
cm=code(manual)
start=cm.index('internal suspend fun ChatViewModel.executeMemoryRollupTool(')
end=cm.index('internal fun ChatViewModel.updateAssistantMessage(',start)
wrapper=cm[start:end]
need('MemoryMaintenanceHost.runManual()' in wrapper,'manual tool must reach shared owner')
need('MemoryMaintenanceHost.runner' not in wrapper and 'app?.let' not in wrapper,'manual must not fall through legacy writer')
need('_memoryEnabled.value' in wrapper and 'maintenance,' in wrapper,'session memory switch must still reach executor')
need('private fun runner(' in ch and 'private fun syncConfig(' in ch and '@Synchronized' in ch,
     'host factory/state writes must be private and installation serialized')
need('configurationListener = listener' in ch and 'registerOnSharedPreferenceChangeListener(listener)' in ch,
     'configuration listener must be strongly held')
need('providerRepository.config.collect' in ch and 'coordinator.signal()' in ch,'provider route changes must re-arm')
need('owner?.refreshProgress()' in ch and ch.index('owner?.refreshProgress()')<ch.index('ProviderExecutionGateway.send('),
     'real calling checkpoint must publish to collectors before gateway await')
need('Channel.CONFLATED' in cc and 'for (ignored in signals)' in cc and 'scope.launch' in cc,
     'one serialized app-owned signal consumer required')
need('delay((due - clock())' in cc and 'signal()' in cc[cc.index('timer = scope.launch'):],
     'timer must really enqueue due opportunity')
need('MAX_NEW_BATCHES = 2' in cc and 'persistYield()' in cc,'bounded drain and durable yield required')
need('collectAsStateWithLifecycle()' in code(ui) and 'MemoryMaintenanceStore' not in code(ui),
     'settings must collect live shared snapshot, not one-shot decode')
need('text = maintenanceStatusDetails(status)' in ui and 'subtitle = maintenanceStatusDetails' not in ui,
     'details must not be hidden by SettingsRow three-line cap')
# Delimit memory registration so an unrelated ConfigField cannot satisfy read-only status.
block=config[config.index('private fun registerMemory('):config.index('private fun registerRuntime(')]
need('ReadOnlyField(' in block and 'path = "memory.maintenanceStatus"' in block and
     'MemoryMaintenanceHost.snapshot().toJson()' in block,'CLI must use same read-only snapshot')
need(not any(x in code(block) for x in ['runManual','runOnce','syncConfig','install(','saveState','clearPark']),
     'get memory.maintenanceStatus must never invoke a mutation')
metrics=text('data/repository/MemoryRepository.kt')
a=metrics.index('private fun dailyLogSizes(');b=metrics.index('// -- memory_write',a)
need('versionDecision(' in metrics[a:b] and '!decision.complete' in metrics[a:b],
     'repository statistics must use exact hash decision and preserve partial')
need('memoryMaintenanceFallbackEntryIds = emptyList' not in ui+host,'must not clear fallback configuration')
if errors:
    print('FAIL D coordinator wiring:');print('\n'.join(' - '+e for e in errors));sys.exit(1)
print(f'OK D coordinator wiring {checks}/{checks}')
