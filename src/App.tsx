import React, {useState, useCallback, useEffect} from 'react';
import {
  View,
  Text,
  TextInput,
  TouchableOpacity,
  ScrollView,
  StyleSheet,
  ActivityIndicator,
  Alert,
  KeyboardAvoidingView,
  Platform,
  StatusBar,
  Linking,
} from 'react-native';
import {
  runUssdSequence,
  startServer,
  stopServer,
  ServerInfo,
  UssdErrorEvent,
  subscribeToUssdErrors,
  isAccessibilityEnabled,
} from './ussd';
import {
  connectRelay,
  disconnectRelay,
  subscribeToRelayStatus,
  RelayStatusEvent,
} from './relay';

type LogEntry = {
  id: number;
  run: number;
  step: number;
  response: string;
  time: string;
  isError?: boolean;
  source?: 'manual' | 'api'; // 'api' = from HTTP server
};

let logIdCounter = 0;

export default function App() {
  const [ussdCode, setUssdCode] = useState('');
  const [sequence, setSequence] = useState('');
  const [repeatCount, setRepeatCount] = useState('1');
  const [simSlot, setSimSlot] = useState('1');
  const [running, setRunning] = useState(false);
  const [log, setLog] = useState<LogEntry[]>([]);
  const [lastResult, setLastResult] = useState<LogEntry | null>(null);
  const [accessibilityEnabled, setAccessibilityEnabled] = useState(true);

  // Re-check accessibility status whenever the sequence field has content
  useEffect(() => {
    if (!sequence.trim()) return;
    isAccessibilityEnabled().then(setAccessibilityEnabled);
  }, [sequence]);

  // Relay state
  const [relayUrl, setRelayUrl]             = useState('');
  const [relayConnected, setRelayConnected] = useState(false);
  const [relayMessage, setRelayMessage]     = useState('Not connected');
  const [relayLoading, setRelayLoading]     = useState(false);

  useEffect(() => {
    const unsub = subscribeToRelayStatus((event: RelayStatusEvent) => {
      setRelayConnected(event.connected);
      setRelayMessage(event.message);
      if (!event.connected) setRelayLoading(false);
    });
    return unsub;
  }, []);

  const handleToggleRelay = useCallback(async () => {
    if (relayConnected) {
      setRelayLoading(true);
      try {
        await disconnectRelay();
        setRelayConnected(false);
        setRelayMessage('Not connected');
      } catch (e: any) {
        Alert.alert('Error', e?.message ?? String(e));
      } finally {
        setRelayLoading(false);
      }
    } else {
      const url = relayUrl.trim();
      if (!url) {
        Alert.alert('Validation', 'Enter the relay WebSocket URL.');
        return;
      }
      if (!url.startsWith('ws://') && !url.startsWith('wss://')) {
        Alert.alert('Validation', 'URL must start with ws:// or wss://');
        return;
      }
      setRelayLoading(true);
      setRelayMessage('Connecting…');
      try {
        await connectRelay(url);
        // Status updates arrive via RelayStatus events
      } catch (e: any) {
        Alert.alert('Error', e?.message ?? String(e));
        setRelayLoading(false);
        setRelayMessage('Not connected');
      }
    }
  }, [relayConnected, relayUrl]);

  // Server state
  const [serverPort, setServerPort] = useState('8080');
  const [apiToken, setApiToken] = useState('');
  const [serverInfo, setServerInfo] = useState<ServerInfo | null>(null);
  const [serverLoading, setServerLoading] = useState(false);

  const appendLog = useCallback(
    (
      run: number,
      step: number,
      response: string,
      isError = false,
      source: 'manual' | 'api' = 'manual',
    ) => {
      const entry: LogEntry = {
        id: ++logIdCounter,
        run,
        step,
        response,
        time: new Date().toLocaleTimeString(),
        isError,
        source,
      };
      setLog(prev => [entry, ...prev]);
      setLastResult(entry);
    },
    [],
  );

  // Subscribe to native UssdError events (fires for both manual and HTTP API failures)
  useEffect(() => {
    const unsub = subscribeToUssdErrors((event: UssdErrorEvent) => {
      appendLog(
        event.failedAtRun,
        event.failedAtStep,
        `ERROR [${event.ussdCode}]: ${event.error}`,
        true,
        'api',
      );
    });
    return unsub;
  }, [appendLog]);

  const handleToggleServer = useCallback(async () => {
    if (serverInfo) {
      // Stop
      setServerLoading(true);
      try {
        await stopServer();
        setServerInfo(null);
      } catch (e: any) {
        Alert.alert('Error', e?.message ?? String(e));
      } finally {
        setServerLoading(false);
      }
    } else {
      // Start
      const port = parseInt(serverPort, 10);
      if (isNaN(port) || port < 1024 || port > 65535) {
        Alert.alert('Validation', 'Port must be between 1024 and 65535.');
        return;
      }
      setServerLoading(true);
      try {
        const info = await startServer(port, apiToken.trim());
        setServerInfo(info);
      } catch (e: any) {
        Alert.alert('Error', e?.message ?? String(e));
      } finally {
        setServerLoading(false);
      }
    }
  }, [serverInfo, serverPort, apiToken]);

  const handleStart = useCallback(async () => {
    const code = ussdCode.trim();
    if (!code) {
      Alert.alert('Validation', 'Please enter a USSD code (e.g. *123#)');
      return;
    }

    const count = parseInt(repeatCount, 10);
    if (isNaN(count) || count < 1) {
      Alert.alert('Validation', 'Repeat count must be a positive number.');
      return;
    }

    // Parse comma- or newline-separated sequence
    const steps = sequence
      .split(/[,\n]/)
      .map(s => s.trim())
      .filter(Boolean);

    const slot = parseInt(simSlot, 10);

    setLog([]);
    setLastResult(null);
    setRunning(true);

    try {
      await runUssdSequence(
        code,
        steps,
        count,
        isNaN(slot) ? -1 : slot,
        (run, step, response) => appendLog(run, step, response, false),
        (event: UssdErrorEvent) =>
          appendLog(event.failedAtRun, event.failedAtStep, `ERROR: ${event.error}`, true),
      );
    } catch (err: any) {
      Alert.alert('Error', err?.message ?? String(err));
    } finally {
      setRunning(false);
    }
  }, [ussdCode, sequence, repeatCount, simSlot, appendLog]);

  return (
    <KeyboardAvoidingView
      style={styles.flex}
      behavior={Platform.OS === 'ios' ? 'padding' : undefined}>
      <StatusBar barStyle="light-content" backgroundColor="#1a237e" />
      <View style={styles.header}>
        <Text style={styles.headerTitle}>USSD Automator</Text>
      </View>

      <ScrollView
        style={styles.flex}
        contentContainerStyle={styles.content}
        keyboardShouldPersistTaps="handled">

        {/* ── Relay Section ── */}
        <View style={[styles.serverCard, {marginBottom: 16}]}>
          <Text style={styles.sectionTitle}>Relay Connection</Text>
          <Text style={styles.hint}>
            Connect to your cloud relay server so the app is reachable from the internet.
          </Text>

          <Text style={styles.label}>Relay WebSocket URL</Text>
          <TextInput
            style={styles.input}
            value={relayUrl}
            onChangeText={setRelayUrl}
            placeholder="wss://your-relay.example.com/device?secret=…"
            autoCapitalize="none"
            autoCorrect={false}
            editable={!relayConnected}
            placeholderTextColor="#9e9e9e"
          />

          <TouchableOpacity
            style={[
              styles.serverButton,
              relayConnected ? styles.serverButtonStop : styles.serverButtonStart,
            ]}
            onPress={handleToggleRelay}
            disabled={relayLoading}
            activeOpacity={0.8}>
            {relayLoading ? (
              <ActivityIndicator color="#fff" />
            ) : (
              <Text style={styles.buttonText}>
                {relayConnected ? 'Disconnect' : 'Connect to Relay'}
              </Text>
            )}
          </TouchableOpacity>

          <View
            style={[
              styles.serverStatus,
              {backgroundColor: relayConnected ? '#e8f5e9' : '#fafafa'},
            ]}>
            <View
              style={[
                styles.statusDot,
                {backgroundColor: relayConnected ? '#2e7d32' : '#9e9e9e'},
              ]}
            />
            <Text style={styles.hint}>{relayMessage}</Text>
          </View>
        </View>

        {/* ── HTTP Server Section ── */}
        <View style={styles.serverCard}>
          <Text style={styles.sectionTitle}>HTTP Endpoint</Text>

          <View style={styles.serverRow}>
            <View style={styles.flex}>
              <Text style={styles.label}>Port</Text>
              <TextInput
                style={styles.input}
                value={serverPort}
                onChangeText={setServerPort}
                keyboardType="number-pad"
                editable={!serverInfo}
                placeholderTextColor="#9e9e9e"
              />
            </View>
            <View style={[styles.flex, {marginLeft: 12}]}>
              <Text style={styles.label}>API Token (optional)</Text>
              <TextInput
                style={styles.input}
                value={apiToken}
                onChangeText={setApiToken}
                placeholder="leave blank to disable"
                autoCorrect={false}
                editable={!serverInfo}
                secureTextEntry
                placeholderTextColor="#9e9e9e"
              />
            </View>
          </View>

          <TouchableOpacity
            style={[
              styles.serverButton,
              serverInfo ? styles.serverButtonStop : styles.serverButtonStart,
            ]}
            onPress={handleToggleServer}
            disabled={serverLoading}
            activeOpacity={0.8}>
            {serverLoading ? (
              <ActivityIndicator color="#fff" />
            ) : (
              <Text style={styles.buttonText}>
                {serverInfo ? 'Stop Server' : 'Start Server'}
              </Text>
            )}
          </TouchableOpacity>

          {serverInfo && (
            <View style={styles.serverStatus}>
              <View style={styles.statusDot} />
              <View style={styles.flex}>
                <Text style={styles.serverUrl}>{serverInfo.url}/run-ussd</Text>
                <Text style={styles.hint}>POST JSON body — tap URL to copy</Text>
                <Text style={styles.hint}>{`{ "ussdCode": "*123#", "sequence": ["1","2"], "repeatCount": 1, "simSlot": -1 }`}</Text>
                {apiToken.trim() !== '' && (
                  <Text style={styles.hint}>Header: X-Api-Token: ••••</Text>
                )}
              </View>
            </View>
          )}
        </View>

        {/* ── Manual Run Section ── */}
        <Text style={[styles.sectionTitle, {marginTop: 20}]}>Manual Run</Text>
        {/* USSD Code */}
        <Text style={styles.label}>USSD Code</Text>
        <TextInput
          style={styles.input}
          placeholder="e.g. *123#"
          value={ussdCode}
          onChangeText={setUssdCode}
          keyboardType="default"
          autoCapitalize="none"
          autoCorrect={false}
          placeholderTextColor="#9e9e9e"
        />

        {/* Sequence */}
        <Text style={styles.label}>Input Sequence</Text>
        <Text style={styles.hint}>
          Comma or newline separated follow-up inputs (e.g. 1, 2, 3)
        </Text>

        {/* Accessibility service notice — shown when sequence has content and service is off */}
        {sequence.trim().length > 0 && !accessibilityEnabled && (
          <TouchableOpacity
            style={styles.accessibilityBanner}
            onPress={() => Linking.openSettings()}
            activeOpacity={0.8}>
            <Text style={styles.accessibilityBannerText}>
              ⚠️  Multi-step USSD needs the Accessibility Service.{'\n'}
              Tap to open Settings → Accessibility → Installed services → enable USSD Automator.
            </Text>
          </TouchableOpacity>
        )}

        <TextInput
          style={[styles.input, styles.multiline]}
          placeholder="1, 2, 3"
          value={sequence}
          onChangeText={setSequence}
          multiline
          numberOfLines={3}
          keyboardType="default"
          autoCorrect={false}
          placeholderTextColor="#9e9e9e"
        />

        {/* Repeat Count */}
        <Text style={styles.label}>Repeat Count</Text>
        <TextInput
          style={styles.input}
          placeholder="1"
          value={repeatCount}
          onChangeText={setRepeatCount}
          keyboardType="number-pad"
          placeholderTextColor="#9e9e9e"
        />

        {/* SIM Slot */}
        <Text style={styles.label}>SIM Slot</Text>
        <Text style={styles.hint}>Which SIM to use for this USSD code</Text>
        <View style={styles.simRow}>
          {[{label: 'Default', value: '-1'}, {label: 'SIM 1', value: '0'}, {label: 'SIM 2', value: '1'}].map(opt => (
            <TouchableOpacity
              key={opt.value}
              style={[styles.simButton, simSlot === opt.value && styles.simButtonActive]}
              onPress={() => setSimSlot(opt.value)}
              activeOpacity={0.7}>
              <Text style={[styles.simButtonText, simSlot === opt.value && styles.simButtonTextActive]}>
                {opt.label}
              </Text>
            </TouchableOpacity>
          ))}
        </View>

        {/* Start Button */}
        <TouchableOpacity
          style={[styles.button, running && styles.buttonDisabled]}
          onPress={handleStart}
          disabled={running}
          activeOpacity={0.8}>
          {running ? (
            <ActivityIndicator color="#fff" />
          ) : (
            <Text style={styles.buttonText}>Start</Text>
          )}
        </TouchableOpacity>

        {/* Last Result Card */}
        {running && (
          <View style={styles.resultCard}>
            <Text style={styles.resultCardTitle}>⏳ Sending USSD…</Text>
            <Text style={styles.resultCardHint}>Waiting for carrier response (up to 15s)</Text>
          </View>
        )}
        {!running && lastResult && (
          <View style={[styles.resultCard, lastResult.isError && styles.resultCardError]}>
            <Text style={[styles.resultCardTitle, lastResult.isError && styles.resultCardTitleError]}>
              {lastResult.isError ? '✗ Failed' : '✓ Response'}
            </Text>
            <Text style={[styles.resultCardResponse, lastResult.isError && styles.resultCardResponseError]}>
              {lastResult.response}
            </Text>
            <Text style={styles.resultCardMeta}>
              Run {lastResult.run} · Step {lastResult.step} · {lastResult.time}
            </Text>
          </View>
        )}

        {/* Log */}
        {log.length > 0 && (
          <View style={styles.logContainer}>
            <View style={styles.logHeader}>
              <Text style={styles.logTitle}>Response Log ({log.length})</Text>
              <TouchableOpacity
                onPress={() => { setLog([]); setLastResult(null); }}
                style={styles.clearButton}
                activeOpacity={0.7}>
                <Text style={styles.clearButtonIcon}>🗑</Text>
              </TouchableOpacity>
            </View>
            {log.map(entry => (
              <View
                key={entry.id}
                style={[styles.logEntry, entry.isError && styles.logEntryError]}>
                <Text style={styles.logMeta}>
                  [{entry.time}]
                  {entry.source === 'api' ? ' [API] ' : ' '}
                  Run {entry.run} · Step {entry.step}
                </Text>
                <Text
                  style={[
                    styles.logResponse,
                    entry.isError && styles.logResponseError,
                  ]}>
                  {entry.response}
                </Text>
              </View>
            ))}
          </View>
        )}
      </ScrollView>
    </KeyboardAvoidingView>
  );
}

const styles = StyleSheet.create({
  flex: {flex: 1, backgroundColor: '#f5f5f5'},
  header: {
    backgroundColor: '#1a237e',
    paddingVertical: 16,
    paddingHorizontal: 20,
    elevation: 4,
  },
  headerTitle: {
    color: '#fff',
    fontSize: 20,
    fontWeight: '700',
    letterSpacing: 0.5,
  },
  content: {
    padding: 20,
    paddingBottom: 40,
  },
  label: {
    fontSize: 14,
    fontWeight: '600',
    color: '#212121',
    marginTop: 16,
    marginBottom: 4,
  },
  hint: {
    fontSize: 12,
    color: '#757575',
    marginBottom: 4,
  },
  accessibilityBanner: {
    backgroundColor: '#fff3e0',
    borderWidth: 1,
    borderColor: '#ff9800',
    borderRadius: 8,
    padding: 12,
    marginTop: 8,
    marginBottom: 4,
  },
  accessibilityBannerText: {
    fontSize: 13,
    color: '#e65100',
    lineHeight: 20,
  },
  input: {
    backgroundColor: '#fff',
    borderWidth: 1,
    borderColor: '#e0e0e0',
    borderRadius: 8,
    paddingHorizontal: 14,
    paddingVertical: 10,
    fontSize: 15,
    color: '#212121',
  },
  multiline: {
    minHeight: 70,
    textAlignVertical: 'top',
  },
  button: {
    marginTop: 28,
    backgroundColor: '#1a237e',
    borderRadius: 10,
    paddingVertical: 14,
    alignItems: 'center',
    elevation: 3,
  },
  buttonDisabled: {
    backgroundColor: '#9e9e9e',
  },
  buttonText: {
    color: '#fff',
    fontSize: 16,
    fontWeight: '700',
    letterSpacing: 0.5,
  },
  logContainer: {
    marginTop: 28,
  },
  logHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    marginBottom: 10,
  },
  clearButton: {
    padding: 6,
    borderRadius: 6,
    backgroundColor: '#fce4e4',
  },
  clearButtonIcon: {
    fontSize: 16,
  },
  logTitle: {
    fontSize: 15,
    fontWeight: '700',
    color: '#1a237e',
    marginBottom: 10,
  },
  logEntry: {
    backgroundColor: '#fff',
    borderRadius: 8,
    padding: 12,
    marginBottom: 8,
    borderLeftWidth: 3,
    borderLeftColor: '#1a237e',
    elevation: 1,
  },
  logEntryError: {
    backgroundColor: '#fff8f8',
    borderLeftColor: '#c62828',
  },
  logMeta: {
    fontSize: 11,
    color: '#757575',
    marginBottom: 4,
  },
  logResponse: {
    fontSize: 14,
    color: '#212121',
  },
  logResponseError: {
    color: '#c62828',
    fontWeight: '600',
  },
  sectionTitle: {
    fontSize: 15,
    fontWeight: '700',
    color: '#1a237e',
    marginBottom: 8,
  },
  serverCard: {
    backgroundColor: '#fff',
    borderRadius: 12,
    padding: 16,
    elevation: 2,
    borderWidth: 1,
    borderColor: '#e8eaf6',
  },
  serverRow: {
    flexDirection: 'row',
    marginBottom: 4,
  },
  serverButton: {
    borderRadius: 8,
    paddingVertical: 12,
    alignItems: 'center',
    marginTop: 12,
    elevation: 2,
  },
  serverButtonStart: {
    backgroundColor: '#2e7d32',
  },
  serverButtonStop: {
    backgroundColor: '#c62828',
  },
  serverStatus: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    marginTop: 12,
    backgroundColor: '#e8f5e9',
    borderRadius: 8,
    padding: 10,
  },
  statusDot: {
    width: 10,
    height: 10,
    borderRadius: 5,
    backgroundColor: '#2e7d32',
    marginTop: 3,
    marginRight: 8,
  },
  serverUrl: {
    fontSize: 13,
    fontWeight: '600',
    color: '#1a237e',
    marginBottom: 4,
  },
  resultCard: {
    marginTop: 16,
    backgroundColor: '#e8f5e9',
    borderRadius: 10,
    padding: 14,
    borderLeftWidth: 4,
    borderLeftColor: '#2e7d32',
    elevation: 1,
  },
  resultCardError: {
    backgroundColor: '#fff8f8',
    borderLeftColor: '#c62828',
  },
  resultCardTitle: {
    fontSize: 14,
    fontWeight: '700',
    color: '#2e7d32',
    marginBottom: 6,
  },
  resultCardTitleError: {
    color: '#c62828',
  },
  resultCardResponse: {
    fontSize: 16,
    fontWeight: '600',
    color: '#212121',
    marginBottom: 6,
  },
  resultCardResponseError: {
    color: '#c62828',
  },
  resultCardMeta: {
    fontSize: 11,
    color: '#757575',
  },
  resultCardHint: {
    fontSize: 12,
    color: '#555',
  },
  simRow: {
    flexDirection: 'row',
    gap: 10,
    marginTop: 4,
  },
  simButton: {
    flex: 1,
    borderWidth: 1.5,
    borderColor: '#bdbdbd',
    borderRadius: 8,
    paddingVertical: 10,
    alignItems: 'center',
    backgroundColor: '#fff',
  },
  simButtonActive: {
    borderColor: '#1a237e',
    backgroundColor: '#e8eaf6',
  },
  simButtonText: {
    fontSize: 14,
    fontWeight: '600',
    color: '#757575',
  },
  simButtonTextActive: {
    color: '#1a237e',
  },
});
