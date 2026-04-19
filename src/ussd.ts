import {NativeModules, DeviceEventEmitter, PermissionsAndroid, Platform} from 'react-native';

const {UssdModule, UssdServerModule} = NativeModules;

// ─── Permission ──────────────────────────────────────────────────────────────

/**
 * Request CALL_PHONE + READ_PHONE_STATE permissions at runtime.
 * READ_PHONE_STATE is needed to list subscriptions for dual-SIM slot selection.
 */
export async function requestCallPermission(): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  try {
    const results = await PermissionsAndroid.requestMultiple([
      PermissionsAndroid.PERMISSIONS.CALL_PHONE,
      PermissionsAndroid.PERMISSIONS.READ_PHONE_STATE,
    ]);
    return results[PermissionsAndroid.PERMISSIONS.CALL_PHONE] === PermissionsAndroid.RESULTS.GRANTED;
  } catch {
    return false;
  }
}

// ─── USSD execution ───────────────────────────────────────────────────────────

/**
 * Send a single USSD code and return the response text.
/**
 * Returns true if the USSD Automator accessibility service is enabled.
 * Multi-step USSD sequences require it on carriers that don't support code chaining.
 */
export async function isAccessibilityEnabled(): Promise<boolean> {
  try {
    return await UssdModule.isAccessibilityEnabled();
  } catch {
    return false;
  }
}

/**
 * Send a single USSD code and return the response text.
 * simSlot: -1 for default SIM, 0 for SIM 1, 1 for SIM 2
 */
export async function sendUssd(
  ussdCode: string,
  simSlot: number = -1,
): Promise<string> {
  if (!UssdModule) throw new Error('UssdModule is not available.');
  return UssdModule.sendUssd(ussdCode, simSlot);
}

export type UssdErrorEvent = {
  ussdCode: string;
  error: string;
  failedAtRun: number;
  failedAtStep: number;
  timestamp: number;
};

export type UssdSuccessEvent = {
  event: 'ussd_success';
  ussdCode: string;
  repeatCount: number;
  responses: Array<{success: boolean; response: string}>;
  timestamp: number;
};

/**
 * Run a USSD sequence (initial code + follow-up inputs) a given number of times.
 * Delegates entirely to the native UssdExecutor.runSequence which:
 *   - For no follow-up steps: uses TelephonyManager.sendUssdRequest().
 *   - For multi-step sequences: dials via Intent(ACTION_CALL) + Accessibility Service,
 *     bypassing TelephonyManager.sendUssdRequest() which returns error -1 on interactive
 *     (menu-based) USSD codes on most carriers.
 */
export async function runUssdSequence(
  ussdCode: string,
  sequence: string[],
  repeatCount: number,
  simSlot: number = -1,
  onProgress?: (run: number, step: number, response: string) => void,
  onError?: (event: UssdErrorEvent) => void,
): Promise<void> {
  const hasPermission = await requestCallPermission();
  if (!hasPermission) {
    throw new Error(
      'CALL_PHONE permission denied. Please grant it in device Settings.',
    );
  }

  type NativeResult = {
    responses: Array<{success: boolean; response: string}>;
    failedAtRun: number;
    failedAtStep: number;
  };

  const result: NativeResult = await UssdModule.runSequence(
    ussdCode,
    sequence,
    repeatCount,
    simSlot,
  );

  // Fire onProgress for each collected response in order.
  // For multi-step runs: stepsPerRun = sequence.length + 1 (each dialog counts).
  // For simple runs: stepsPerRun = 1.
  const stepsPerRun = sequence.length === 0 ? 1 : sequence.length + 1;
  result.responses.forEach((r, idx) => {
    const run = Math.floor(idx / stepsPerRun) + 1;
    const step = idx % stepsPerRun;
    onProgress?.(run, step, r.response);
  });

  if (result.failedAtRun > 0) {
    const errorMsg =
      result.responses[result.responses.length - 1]?.response ??
      'USSD sequence failed';
    const event: UssdErrorEvent = {
      ussdCode,
      error: errorMsg,
      failedAtRun: result.failedAtRun,
      failedAtStep: result.failedAtStep,
      timestamp: Date.now(),
    };
    onError?.(event);
    throw new Error(errorMsg);
  }
}

// ─── Error event subscription ─────────────────────────────────────────────────

/**
 * Subscribe to native USSD error events emitted by both the RN bridge and
 * the HTTP server (when USSD requests fail from web/API clients).
 *
 * Returns an unsubscribe function. Call it on component unmount.
 *
 * @example
 *   const unsub = subscribeToUssdErrors(e => console.log(e.error));
 *   return () => unsub();
 */
export function subscribeToUssdErrors(
  handler: (event: UssdErrorEvent) => void,
): () => void {
  const sub = DeviceEventEmitter.addListener('UssdError', handler);
  return () => sub.remove();
}

/**
 * Subscribe to native USSD success events emitted by the HTTP server when a
 * USSD sequence completes without error.  Useful for updating UI when
 * requests originate from the web/API layer rather than the app directly.
 *
 * Returns an unsubscribe function. Call it on component unmount.
 */
export function subscribeToUssdSuccess(
  handler: (event: UssdSuccessEvent) => void,
): () => void {
  const sub = DeviceEventEmitter.addListener('UssdSuccess', handler);
  return () => sub.remove();
}

// ─── HTTP server ──────────────────────────────────────────────────────────────

export type ServerInfo = {port: number; ip: string; url: string};

/**
 * Start the embedded HTTP server.
 * Returns the device IP, port, and full URL.
 */
export async function startServer(
  port: number = 8080,
  apiToken: string = '',
): Promise<ServerInfo> {
  if (!UssdServerModule) throw new Error('UssdServerModule is not available.');
  return UssdServerModule.startServer(port, apiToken);
}

/** Stop the embedded HTTP server. */
export async function stopServer(): Promise<void> {
  if (!UssdServerModule) throw new Error('UssdServerModule is not available.');
  return UssdServerModule.stopServer();
}

/** Returns true if the server is currently running. */
export async function isServerRunning(): Promise<boolean> {
  if (!UssdServerModule) return false;
  return UssdServerModule.isRunning();
}
