import { NativeModules, NativeEventEmitter } from 'react-native';

const { RelayModule } = NativeModules;
const emitter = new NativeEventEmitter(RelayModule);

export interface RelayStatusEvent {
  connected: boolean;
  message: string;
}

/**
 * Start a persistent WebSocket connection to the relay server.
 *
 * @param relayWsUrl  Full WebSocket URL, e.g.
 *   wss://your-relay.example.com/device?secret=DEVICE_SECRET&deviceId=default
 */
export function connectRelay(relayWsUrl: string): Promise<void> {
  return RelayModule.connect(relayWsUrl);
}

/** Close the relay WebSocket connection. */
export function disconnectRelay(): Promise<void> {
  return RelayModule.disconnect();
}

/** Returns true when the underlying WebSocket is currently open. */
export function isRelayConnected(): Promise<boolean> {
  return RelayModule.isConnected();
}

/**
 * Subscribe to relay connection-status events.
 *
 * @returns Unsubscribe function — call it in a useEffect cleanup.
 */
export function subscribeToRelayStatus(
  handler: (event: RelayStatusEvent) => void,
): () => void {
  const sub = emitter.addListener('RelayStatus', handler);
  return () => sub.remove();
}
