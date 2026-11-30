/**
 * SilentSnap — Silent Screenshot via Android Accessibility Service
 *
 * Features:
 * - Single silent screenshot (in-app & delayed)
 * - Auto-Snap: continuously takes screenshots every 5s while in other apps,
 *   and automatically stops the instant you return back to SilentSnap!
 * - Floating camera widget
 * - Background foreground service + notification snap
 * - Quick settings tile
 *
 * @format
 */

import React, {useState, useCallback, useRef, useEffect} from 'react';
import {
  NativeModules,
  Alert,
  StyleSheet,
  Text,
  View,
  TouchableOpacity,
  StatusBar,
  Animated,
  Easing,
  ActivityIndicator,
  ToastAndroid,
  AppState,
  Switch,
  ScrollView,
  TextInput,
  Platform,
  PermissionsAndroid,
  DeviceEventEmitter,
  SafeAreaView,
} from 'react-native';

const SafeAreaProvider = ({children}: {children: React.ReactNode}) => (
  <View style={{flex: 1, backgroundColor: '#0B0F19'}}>{children}</View>
);

// ── Native Bridge ────────────────────────────────────────────────────────
interface ISilentSnapModule {
  isAccessibilityServiceEnabled(): Promise<boolean>;
  openAccessibilitySettings(): Promise<boolean>;
  captureScreen(): Promise<string>;
  captureScreenToPath(outputPath: string): Promise<string>;
  minimizeApp(): void;
  startAutoSnap(intervalSeconds: number): Promise<boolean>;
  stopAutoSnap(): Promise<number>;
  isAutoSnapRunning(): Promise<boolean>;
  getAutoSnapCount(): Promise<number>;
  getLastCompletedCount(): Promise<number>;
  isOverlayPermissionGranted(): Promise<boolean>;
  requestOverlayPermission(): Promise<boolean>;
  startFloatingButton(): Promise<boolean>;
  stopFloatingButton(): Promise<boolean>;
  isFloatingButtonRunning(): Promise<boolean>;
  startBackgroundService(): Promise<boolean>;
  stopBackgroundService(): Promise<boolean>;
  isBackgroundServiceRunning(): Promise<boolean>;
  isBatteryOptimizationIgnored(): Promise<boolean>;
  requestIgnoreBatteryOptimization(): Promise<boolean>;
  areNotificationsEnabled(): Promise<boolean>;
  openNotificationSettings(): Promise<boolean>;
  openAutoStartSettings(): Promise<boolean>;
  isLiveStreaming(): Promise<boolean>;
  startLiveStream(): Promise<boolean>;
  stopLiveStream(): Promise<boolean>;
  isAppIconHidden(): Promise<boolean>;
  setAppIconHidden(hidden: boolean): Promise<boolean>;
  setAppDisguise(mode: string): Promise<string>;
  getAppDisguise(): Promise<string>;
  startRemoteServer(port: number): Promise<string>;
  stopRemoteServer(): Promise<boolean>;
  isRemoteServerRunning(): Promise<boolean>;
  getRemoteServerUrl(): Promise<string | null>;
  getDeviceIpAddress(): Promise<string | null>;
  copyToClipboard(text: string): Promise<boolean>;
  setCloudConfig(url: string, enabled: boolean): Promise<boolean>;
  getCloudServerUrl(): Promise<string>;
  isCloudSyncEnabled(): Promise<boolean>;
  isCloudConnected(): Promise<boolean>;
  isUrlInputVisible(): Promise<boolean>;
  setUrlInputVisible(visible: boolean): Promise<boolean>;
  hasCameraPermission(): Promise<boolean>;
  isCameraStreaming(): Promise<boolean>;
  getCameraFacing(): Promise<string>;
  startCameraStream(facing: string): Promise<boolean>;
  stopCameraStream(): Promise<boolean>;
  switchCameraFacing(facing: string): Promise<string>;
}

const {SilentSnapModule} = NativeModules as {
  SilentSnapModule: ISilentSnapModule;
};

function App(): React.JSX.Element {
  const [isA11yEnabled, setIsA11yEnabled] = useState(false);
  const [isCheckingA11y, setIsCheckingA11y] = useState(false);
  const [isFloatingActive, setIsFloatingActive] = useState(false);
  const [isBackgroundActive, setIsBackgroundActive] = useState(false);
  const [isBatteryIgnored, setIsBatteryIgnored] = useState(false);
  const [isAutoSnapActive, setIsAutoSnapActive] = useState(false);
  const [autoSnapCount, setAutoSnapCount] = useState(0);
  const [isIconHidden, setIsIconHidden] = useState(true);
  const [disguiseMode, setDisguiseMode] = useState<string>('hidden');
  const [isRemoteActive, setIsRemoteActive] = useState(false);
  const [remoteUrl, setRemoteUrl] = useState<string | null>(null);
  const [deviceIp, setDeviceIp] = useState<string | null>(null);
  const [isCloudEnabled, setIsCloudEnabled] = useState(true);
  const [cloudUrlInput, setCloudUrlInput] = useState('http://129.225.121.82:3000');
  const [isUrlInputVisible, setIsUrlInputVisible] = useState(false);
  const [isCloudConnected, setIsCloudConnected] = useState(false);
  const [isLiveActive, setIsLiveActive] = useState(false);
  const [hasCameraPerm, setHasCameraPerm] = useState(false);
  const [isCameraActive, setIsCameraActive] = useState(false);
  const [cameraFacing, setCameraFacing] = useState<'back' | 'front'>('back');
  const [isCapturing, setIsCapturing] = useState(false);
  const [countdown, setCountdown] = useState<number | null>(null);
  const [lastCapturePath, setLastCapturePath] = useState<string | null>(null);
  const [statusMessage, setStatusMessage] = useState(
    'Checking Accessibility Service status…',
  );

  // Animations
  const pulseAnim = useRef(new Animated.Value(1)).current;
  const fadeAnim = useRef(new Animated.Value(0)).current;
  const slideAnim = useRef(new Animated.Value(25)).current;

  // Check state
  const checkState = useCallback(async () => {
    setIsCheckingA11y(true);
    try {
      const a11yActive = await SilentSnapModule.isAccessibilityServiceEnabled();
      setIsA11yEnabled(a11yActive);

      const floatingActive =
        await SilentSnapModule.isFloatingButtonRunning();
      setIsFloatingActive(floatingActive);

      const bgActive =
        await SilentSnapModule.isBackgroundServiceRunning();
      setIsBackgroundActive(bgActive);

      const battIgnored =
        await SilentSnapModule.isBatteryOptimizationIgnored();
      setIsBatteryIgnored(battIgnored);

      const autoSnapRunning =
        await SilentSnapModule.isAutoSnapRunning();
      setIsAutoSnapActive(autoSnapRunning);

      const liveStreaming = await SilentSnapModule.isLiveStreaming();
      setIsLiveActive(liveStreaming);

      const camPerm = await SilentSnapModule.hasCameraPermission();
      setHasCameraPerm(camPerm);
      const camActive = await SilentSnapModule.isCameraStreaming();
      setIsCameraActive(camActive);
      const camFacing = await SilentSnapModule.getCameraFacing();
      setCameraFacing(camFacing === 'front' ? 'front' : 'back');

      const iconHidden = await SilentSnapModule.isAppIconHidden();
      setIsIconHidden(iconHidden);

      const currentDisguise = await SilentSnapModule.getAppDisguise();
      setDisguiseMode(currentDisguise);

      const isServerRunning = await SilentSnapModule.isRemoteServerRunning();
      setIsRemoteActive(isServerRunning);
      const sUrl = await SilentSnapModule.getRemoteServerUrl();
      setRemoteUrl(sUrl);
      const ip = await SilentSnapModule.getDeviceIpAddress();
      setDeviceIp(ip);

      const cloudEnabled = await SilentSnapModule.isCloudSyncEnabled();
      setIsCloudEnabled(cloudEnabled);
      const savedCloudUrl = await SilentSnapModule.getCloudServerUrl();
      setCloudUrlInput(savedCloudUrl || 'http://129.225.121.82:3000');
      const urlVis = await SilentSnapModule.isUrlInputVisible();
      setIsUrlInputVisible(urlVis);
      const cloudConn = await SilentSnapModule.isCloudConnected();
      setIsCloudConnected(cloudConn);

      if (a11yActive) {
        setStatusMessage(
          'Accessibility Service Active! Ready to capture any app silently.',
        );
      } else {
        setStatusMessage(
          'Service is OFF. Tap "Enable Service" below to activate in Settings.',
        );
      }
    } catch (e: any) {
      setStatusMessage('Status check error: ' + (e?.message ?? 'unknown'));
    } finally {
      setIsCheckingA11y(false);
    }
  }, []);

  useEffect(() => {
    Animated.parallel([
      Animated.timing(fadeAnim, {
        toValue: 1,
        duration: 700,
        useNativeDriver: true,
      }),
      Animated.timing(slideAnim, {
        toValue: 0,
        duration: 700,
        easing: Easing.out(Easing.cubic),
        useNativeDriver: true,
      }),
    ]).start();

    checkState();

    const urlVisibilitySub = DeviceEventEmitter.addListener(
      'onUrlInputVisibilityChanged',
      (visible: boolean) => {
        setIsUrlInputVisible(Boolean(visible));
      },
    );

    // When user returns to SilentSnap from another app:
    const subscription = AppState.addEventListener('change', async nextState => {
      if (nextState !== 'active') {
        setIsCameraActive(false);
      }
      if (nextState === 'active') {
        try {
          const wasRunning = await SilentSnapModule.isAutoSnapRunning();
          const count = await SilentSnapModule.getLastCompletedCount();
          if (count > 0 && !wasRunning) {
            setAutoSnapCount(count);
            setIsAutoSnapActive(false);
            Alert.alert(
              'Auto-Snap Stopped ✅',
              `Welcome back! Captured ${count} screenshot(s) every 5s while in other apps (even after closing from Recents)!\n\nAll saved directly to your Gallery (Pictures/Screenshots)!`,
            );
          }
        } catch (_) {}
        checkState();
      }
    });

    return () => {
      urlVisibilitySub.remove();
      subscription.remove();
    };
  }, [checkState, fadeAnim, slideAnim]);

  // Pulse animation
  useEffect(() => {
    if (isA11yEnabled) {
      const loop = Animated.loop(
        Animated.sequence([
          Animated.timing(pulseAnim, {
            toValue: 1.03,
            duration: 1000,
            easing: Easing.inOut(Easing.ease),
            useNativeDriver: true,
          }),
          Animated.timing(pulseAnim, {
            toValue: 1,
            duration: 1000,
            easing: Easing.inOut(Easing.ease),
            useNativeDriver: true,
          }),
        ]),
      );
      loop.start();
      return () => loop.stop();
    }
  }, [isA11yEnabled, pulseAnim]);

  // Open Settings
  const handleOpenSettings = useCallback(async () => {
    try {
      await SilentSnapModule.openAccessibilitySettings();
      ToastAndroid.show(
        'Find "SilentSnap" and toggle it ON',
        ToastAndroid.LONG,
      );
    } catch (error: any) {
      Alert.alert('Error', error?.message ?? 'Failed to open settings');
    }
  }, []);

  // ── AUTO-SNAP FEATURE (Continuous 5s loop until return) ───────────────
  const handleToggleAutoSnap = useCallback(async () => {
    if (!isA11yEnabled) {
      handleOpenSettings();
      return;
    }

    try {
      if (isAutoSnapActive) {
        const count = await SilentSnapModule.stopAutoSnap();
        setIsAutoSnapActive(false);
        ToastAndroid.show(
          `🛑 Auto-snap stopped! Captured ${count} screenshots.`,
          ToastAndroid.LONG,
        );
      } else {
        await SilentSnapModule.startAutoSnap(5);
        setIsAutoSnapActive(true);
        // App automatically minimizes from native method!
      }
    } catch (e: any) {
      Alert.alert('Auto-Snap Error', e?.message ?? 'Failed to start auto-snap');
    }
  }, [isA11yEnabled, isAutoSnapActive, handleOpenSettings]);

  // Toggle Background Service (System App Mode)
  const handleToggleBackgroundService = useCallback(async () => {
    if (!isA11yEnabled) {
      Alert.alert(
        'Enable Service First',
        'Please turn ON SilentSnap in Accessibility Settings first.',
      );
      return;
    }

    try {
      if (isBackgroundActive) {
        await SilentSnapModule.stopBackgroundService();
        setIsBackgroundActive(false);
        ToastAndroid.show('Background service stopped', ToastAndroid.SHORT);
      } else {
        // Request POST_NOTIFICATIONS permission on Android 13+ (API 33+)
        if (Platform.OS === 'android' && Platform.Version >= 33) {
          try {
            const hasNotif = await PermissionsAndroid.check(
              PermissionsAndroid.PERMISSIONS.POST_NOTIFICATIONS,
            );
            if (!hasNotif) {
              const status = await PermissionsAndroid.request(
                PermissionsAndroid.PERMISSIONS.POST_NOTIFICATIONS,
                {
                  title: 'Notification Permission Required',
                  message:
                    'SilentSnap needs notification permission to show the persistent "Snap Screen" action in your notification drawer.',
                  buttonPositive: 'Allow',
                  buttonNegative: 'Deny',
                },
              );
              if (status !== PermissionsAndroid.RESULTS.GRANTED) {
                ToastAndroid.show(
                  'Note: Notifications are disabled in Settings. Service is active in background.',
                  ToastAndroid.LONG,
                );
              }
            }
          } catch (_: any) {}
        }

        await SilentSnapModule.startBackgroundService();
        setIsBackgroundActive(true);
        ToastAndroid.show(
          '⚡ Running in background with "Snap Screen" notification!',
          ToastAndroid.LONG,
        );
      }
    } catch (e: any) {
      Alert.alert('Background Service Error', e?.message ?? 'Failed to toggle');
    }
  }, [isA11yEnabled, isBackgroundActive]);

  // Open OEM Auto-Start Settings (Xiaomi, Samsung, Oppo, Vivo, OnePlus)
  const handleAutoStartSettings = useCallback(async () => {
    try {
      await SilentSnapModule.openAutoStartSettings();
      ToastAndroid.show(
        'Enable "Auto-Start" / "Allow background activity" so SilentSnap starts on reboot',
        ToastAndroid.LONG,
      );
    } catch (e: any) {
      Alert.alert('Auto-Start Settings', e?.message ?? 'Failed to open settings');
    }
  }, []);

  // Request Battery Optimization Exemption
  const handleBatteryOptimization = useCallback(async () => {
    try {
      await SilentSnapModule.requestIgnoreBatteryOptimization();
      ToastAndroid.show(
        'Choose "Unrestricted" / "Don\'t Optimize" for SilentSnap',
        ToastAndroid.LONG,
      );
      setTimeout(checkState, 1500);
    } catch (e: any) {
      Alert.alert('Battery Settings', e?.message ?? 'Failed to open');
    }
  }, [checkState]);

  // Toggle Floating Camera
  const handleToggleFloating = useCallback(async () => {
    if (!isA11yEnabled) {
      Alert.alert(
        'Enable Service First',
        'Please turn ON SilentSnap in Accessibility Settings before launching the floating camera button.',
      );
      return;
    }

    try {
      if (isFloatingActive) {
        await SilentSnapModule.stopFloatingButton();
        setIsFloatingActive(false);
        ToastAndroid.show('Floating camera closed', ToastAndroid.SHORT);
      } else {
        const hasOverlayPermission =
          await SilentSnapModule.isOverlayPermissionGranted();
        if (!hasOverlayPermission) {
          Alert.alert(
            'Display Over Other Apps',
            'To show the floating camera button over other apps, please allow "Display over other apps" permission.',
            [
              {text: 'Cancel', style: 'cancel'},
              {
                text: 'Allow',
                onPress: () => SilentSnapModule.requestOverlayPermission(),
              },
            ],
          );
          return;
        }

        await SilentSnapModule.startFloatingButton();
        setIsFloatingActive(true);
        ToastAndroid.show(
          '📸 Floating camera button active! Tap it anytime to snap.',
          ToastAndroid.LONG,
        );
      }
    } catch (e: any) {
      Alert.alert('Floating Button Error', e?.message ?? 'Failed to toggle');
    }
  }, [isA11yEnabled, isFloatingActive]);

  // Select App Disguise Mode (Calculator / Notes / SilentSnap / Hidden)
  const handleSelectDisguise = useCallback(async (mode: string) => {
    try {
      await SilentSnapModule.setAppDisguise(mode);
      setDisguiseMode(mode);
      setIsIconHidden(mode === 'hidden');

      if (mode === 'calculator') {
        ToastAndroid.show(
          '🔢 Disguised as Calculator! Launcher icon & title will update in a few seconds.',
          ToastAndroid.LONG,
        );
      } else if (mode === 'notes') {
        ToastAndroid.show(
          '📝 Disguised as Notes! Launcher icon & title will update in a few seconds.',
          ToastAndroid.LONG,
        );
      } else if (mode === 'hidden') {
        ToastAndroid.show(
          '🕶️ Icon disabled! Open anytime via silentsnap://open',
          ToastAndroid.LONG,
        );
      } else {
        ToastAndroid.show(
          '📸 Restored default SilentSnap icon and title!',
          ToastAndroid.LONG,
        );
      }
    } catch (e: any) {
      Alert.alert('Disguise Error', e?.message ?? 'Failed to update app disguise');
    }
  }, []);

  // Toggle Hide App Icon (Stealth Mode)
  const handleToggleHideAppIcon = useCallback(async (shouldHide: boolean) => {
    handleSelectDisguise(shouldHide ? 'hidden' : 'default');
  }, [handleSelectDisguise]);

  // Toggle Remote Web Dashboard & REST API
  const handleToggleRemoteServer = useCallback(async () => {
    try {
      if (isRemoteActive) {
        await SilentSnapModule.stopRemoteServer();
        setIsRemoteActive(false);
        setRemoteUrl(null);
        ToastAndroid.show('Remote Web Dashboard stopped', ToastAndroid.SHORT);
      } else {
        const url = await SilentSnapModule.startRemoteServer(8080);
        setIsRemoteActive(true);
        setRemoteUrl(url);
        ToastAndroid.show(
          `🌐 Remote Dashboard active at ${url}`,
          ToastAndroid.LONG,
        );
      }
    } catch (e: any) {
      Alert.alert('Remote Server Error', e?.message ?? 'Failed to toggle server');
    }
  }, [isRemoteActive]);

  const handleCopyRemoteUrl = useCallback(async () => {
    if (!remoteUrl) return;
    try {
      await SilentSnapModule.copyToClipboard(remoteUrl);
      ToastAndroid.show(`Copied: ${remoteUrl}`, ToastAndroid.SHORT);
    } catch (_) {
      ToastAndroid.show(`URL: ${remoteUrl}`, ToastAndroid.LONG);
    }
  }, [remoteUrl]);

  // Toggle Cloud Node.js Sync
  const handleToggleCloudSync = useCallback(async (enable: boolean) => {
    const targetUrl = cloudUrlInput.trim() || 'http://129.225.121.82:3000';
    try {
      await SilentSnapModule.setCloudConfig(targetUrl, enable);
      setIsCloudEnabled(enable);
      setCloudUrlInput(targetUrl);
      ToastAndroid.show(
        enable ? '☁️ Cloud Sync enabled! Connecting...' : 'Cloud Sync stopped',
        ToastAndroid.SHORT,
      );
      setTimeout(checkState, 2000);
    } catch (e: any) {
      Alert.alert('Cloud Sync Error', e?.message ?? 'Failed to update configuration');
    }
  }, [cloudUrlInput, checkState]);

  const handleSaveCustomUrl = useCallback(async () => {
    const trimmed = cloudUrlInput.trim().replace(/\/+$/, '');
    if (!trimmed.startsWith('http://') && !trimmed.startsWith('https://')) {
      Alert.alert('Invalid Server URL', 'Please enter a valid URL starting with http:// or https://');
      return;
    }
    try {
      await SilentSnapModule.setCloudConfig(trimmed, true);
      await SilentSnapModule.setUrlInputVisible(false);
      setIsCloudEnabled(true);
      setCloudUrlInput(trimmed);
      setIsUrlInputVisible(false);
      ToastAndroid.show('✅ Server URL saved & hidden', ToastAndroid.SHORT);
      setTimeout(checkState, 1500);
    } catch (e: any) {
      Alert.alert('Save URL Error', e?.message ?? 'Failed to update server URL');
    }
  }, [cloudUrlInput, checkState]);

  // Toggle Real-Time Live Screen Stream to Node.js Dashboard
  const handleToggleLiveStream = useCallback(async () => {
    if (!isA11yEnabled) {
      handleOpenSettings();
      return;
    }
    if (!cloudUrlInput.trim()) {
      Alert.alert(
        'Cloud Sync Inactive',
        'Cloud connection is not active. Please ensure Cloud Sync is toggled on.',
      );
      return;
    }

    try {
      if (isLiveActive) {
        await SilentSnapModule.stopLiveStream();
        setIsLiveActive(false);
        ToastAndroid.show('Live screen streaming stopped', ToastAndroid.SHORT);
      } else {
        await SilentSnapModule.startLiveStream();
        setIsLiveActive(true);
        ToastAndroid.show('🔴 Live stream active! Streaming screen to Node.js dashboard.', ToastAndroid.LONG);
      }
    } catch (e: any) {
      Alert.alert('Live Stream Error', e?.message ?? 'Failed to toggle live stream');
    }
  }, [isA11yEnabled, cloudUrlInput, isLiveActive, handleOpenSettings]);

  // Toggle Foreground-Only Camera Monitor (Front / Back)
  const handleToggleCameraMonitor = useCallback(async () => {
    try {
      if (isCameraActive) {
        await SilentSnapModule.stopCameraStream();
        setIsCameraActive(false);
        ToastAndroid.show('Camera monitor stopped', ToastAndroid.SHORT);
        return;
      }

      if (Platform.OS === 'android') {
        const alreadyGranted = await PermissionsAndroid.check(
          PermissionsAndroid.PERMISSIONS.CAMERA,
        );
        if (!alreadyGranted) {
          const result = await PermissionsAndroid.request(
            PermissionsAndroid.PERMISSIONS.CAMERA,
            {
              title: 'Foreground Camera Permission',
              message:
                'SilentSnap needs Camera permission only while the app is open on screen in Foreground Camera Monitor mode.',
              buttonPositive: 'Allow',
              buttonNegative: 'Cancel',
            },
          );
          if (result !== PermissionsAndroid.RESULTS.GRANTED) {
            setHasCameraPerm(false);
            Alert.alert('Permission Denied', 'Camera permission is required for Camera Monitor mode.');
            return;
          }
        }
        setHasCameraPerm(true);
      }

      await SilentSnapModule.startCameraStream(cameraFacing);
      setIsCameraActive(true);
      ToastAndroid.show(
        `📷 Foreground Camera Active (${cameraFacing === 'front' ? 'Front' : 'Back'})`,
        ToastAndroid.SHORT,
      );
    } catch (e: any) {
      setIsCameraActive(false);
      Alert.alert('Camera Monitor Error', e?.message ?? 'Failed to toggle camera monitor');
    }
  }, [isCameraActive, cameraFacing]);

  const handleSwitchCameraFacing = useCallback(
    async (nextFacing: 'back' | 'front') => {
      setCameraFacing(nextFacing);
      if (!isCameraActive) {
        ToastAndroid.show(
          `Selected ${nextFacing === 'front' ? 'Front' : 'Back'} camera for next start`,
          ToastAndroid.SHORT,
        );
        return;
      }
      try {
        await SilentSnapModule.switchCameraFacing(nextFacing);
        ToastAndroid.show(
          `Switched to ${nextFacing === 'front' ? 'Front 🤳' : 'Back 📷'} camera`,
          ToastAndroid.SHORT,
        );
      } catch (e: any) {
        Alert.alert('Switch Camera Error', e?.message ?? 'Failed to switch camera lens');
      }
    },
    [isCameraActive],
  );

  // Core capture
  const doCapture = useCallback(async (isDelayed = false) => {
    setIsCapturing(true);
    setStatusMessage('Capturing screen silently…');

    try {
      const result = await SilentSnapModule.captureScreen();
      setLastCapturePath(result);
      setStatusMessage(`Saved to ${result}`);

      if (isDelayed) {
        ToastAndroid.show(
          `📸 Silent screenshot saved!\n${result}`,
          ToastAndroid.LONG,
        );
      } else {
        Alert.alert('Success ✅', `Screenshot saved directly to Gallery:\n\n${result}`);
      }
    } catch (error: any) {
      const msg = error?.message ?? 'Capture failed.';
      setStatusMessage(msg);
      if (isDelayed) {
        ToastAndroid.show(`❌ Failed: ${msg}`, ToastAndroid.LONG);
      } else {
        Alert.alert('Capture Failed', msg);
      }
    } finally {
      setIsCapturing(false);
      setCountdown(null);
    }
  }, []);

  // 1. Instant Capture
  const handleInstantCapture = useCallback(() => {
    if (!isA11yEnabled) {
      handleOpenSettings();
      return;
    }
    doCapture(false);
  }, [isA11yEnabled, doCapture, handleOpenSettings]);

  return (
    <SafeAreaProvider>
      <StatusBar barStyle="light-content" />
      <SafeAreaView style={styles.safeArea}>
        <ScrollView
          contentContainerStyle={styles.scrollContent}
          showsVerticalScrollIndicator={false}>
          {/* Header */}
          <Animated.View
            style={[
              styles.header,
              {opacity: fadeAnim, transform: [{translateY: slideAnim}]},
            ]}>
            <Text style={styles.logo}>📸</Text>
            <Text style={styles.title}>SilentSnap</Text>
            <Text style={styles.subtitle}>
              Silent Screenshot for Any App • Standalone
            </Text>
            <View style={styles.noShizukuBadge}>
              <Text style={styles.noShizukuText}>✨ No Shizuku • No Root Needed</Text>
            </View>
          </Animated.View>

          {/* Status Card */}
          <Animated.View
            style={[
              styles.statusCard,
              {opacity: fadeAnim, transform: [{translateY: slideAnim}]},
            ]}>
            <View style={styles.statusRow}>
              <View
                style={[
                  styles.statusDot,
                  {backgroundColor: isA11yEnabled ? '#00E676' : '#FF5252'},
                ]}
              />
              <Text style={styles.statusLabel}>
                {isA11yEnabled ? 'SERVICE ACTIVE' : 'SERVICE REQUIRED'}
              </Text>
              {isCheckingA11y && (
                <ActivityIndicator
                  color="#4FC3F7"
                  size="small"
                  style={styles.spinner}
                />
              )}
            </View>

            <Text style={styles.statusMessage}>{statusMessage}</Text>

            {!isA11yEnabled && (
              <TouchableOpacity
                style={styles.enableButton}
                activeOpacity={0.8}
                onPress={handleOpenSettings}>
                <Text style={styles.enableButtonText}>
                  ⚙️ Tap to Enable in Settings
                </Text>
              </TouchableOpacity>
            )}

            {lastCapturePath && (
              <View style={styles.pathContainer}>
                <Text style={styles.pathLabel}>Last saved screenshot:</Text>
                <Text style={styles.pathValue} numberOfLines={2}>
                  {lastCapturePath}
                </Text>
              </View>
            )}
          </Animated.View>

          {/* 🌟 AUTO-SNAP CONTINUOUS 5s FEATURE 🌟 */}
          <Animated.View style={[styles.card, styles.autoSnapCard, {opacity: fadeAnim}]}>
            <View style={styles.cardHeader}>
              <View style={styles.cardTextCol}>
                <View style={styles.autoSnapBadgeRow}>
                  <Text style={styles.cardTitle}>Auto-Snap Other App (Every 5s)</Text>
                  {isAutoSnapActive && (
                    <View style={styles.liveIndicator}>
                      <Text style={styles.liveText}>● ACTIVE</Text>
                    </View>
                  )}
                </View>
                <Text style={styles.cardDesc}>
                  Minimizes app & keeps snapping every 5 seconds even if closed from Recents! Automatically stops the second you reopen SilentSnap.
                </Text>
              </View>
            </View>

            <TouchableOpacity
              style={[
                styles.autoSnapButton,
                isAutoSnapActive ? styles.autoSnapButtonActive : styles.autoSnapButtonIdle,
                !isA11yEnabled && styles.buttonDisabled,
              ]}
              activeOpacity={0.8}
              onPress={handleToggleAutoSnap}
              disabled={!isA11yEnabled}>
              <Text style={styles.autoSnapBtnIcon}>
                {isAutoSnapActive ? '🛑' : '🔁'}
              </Text>
              <View style={styles.buttonTextCol}>
                <Text style={styles.autoSnapBtnText}>
                  {isAutoSnapActive
                    ? 'Stop Auto-Snap (Or Just Return to App)'
                    : 'Start Auto-Snap Other App (Every 5s)'}
                </Text>
                <Text style={styles.autoSnapBtnSub}>
                  {isAutoSnapActive
                    ? 'Snapping in background every 5s…'
                    : 'Switch to any app • stops when you open SilentSnap'}
                </Text>
              </View>
            </TouchableOpacity>
          </Animated.View>

          {/* 🔴 LIVE SCREEN STREAMING CARD */}
          <Animated.View style={[styles.card, {opacity: fadeAnim}]}>
            <View style={styles.cardHeader}>
              <View style={styles.cardTextCol}>
                <View style={styles.autoSnapBadgeRow}>
                  <Text style={styles.cardTitle}>Live Screen Streaming</Text>
                  {isLiveActive && (
                    <View style={[styles.liveIndicator, {backgroundColor: '#DC2626'}]}>
                      <Text style={styles.liveText}>● LIVE NOW</Text>
                    </View>
                  )}
                </View>
                <Text style={styles.cardDesc}>
                  Stream phone screen silently to your Node.js Web Dashboard in real time without root or popups.
                </Text>
              </View>
            </View>

            <TouchableOpacity
              style={[
                styles.autoSnapButton,
                isLiveActive ? {backgroundColor: '#DC2626', borderColor: '#EF4444'} : styles.autoSnapButtonIdle,
                (!isA11yEnabled || !cloudUrlInput.trim()) && styles.buttonDisabled,
              ]}
              activeOpacity={0.8}
              onPress={handleToggleLiveStream}
              disabled={!isA11yEnabled}>
              <Text style={styles.autoSnapBtnIcon}>
                {isLiveActive ? '⏹️' : '🔴'}
              </Text>
              <View style={styles.buttonTextCol}>
                <Text style={styles.autoSnapBtnText}>
                  {isLiveActive ? 'Stop Live Screen Stream' : 'Start Live Screen Stream'}
                </Text>
                <Text style={styles.autoSnapBtnSub}>
                  {isLiveActive
                    ? 'Streaming live frames to your Node.js dashboard…'
                    : 'Watch your phone screen in real time from browser'}
                </Text>
              </View>
            </TouchableOpacity>
          </Animated.View>

          {/* Background Service (System App Mode) */}
          <Animated.View style={[styles.card, {opacity: fadeAnim}]}>
            <View style={styles.cardHeader}>
              <View style={styles.cardTextCol}>
                <Text style={styles.cardTitle}>Run in Background (System Mode)</Text>
                <Text style={styles.cardDesc}>
                  Ongoing notification with a "Snap Screen" action you can tap from any app.
                </Text>
              </View>
              <Switch
                value={isBackgroundActive}
                onValueChange={handleToggleBackgroundService}
                thumbColor={isBackgroundActive ? '#00E676' : '#78909C'}
                trackColor={{false: '#2C3A5A', true: '#1B5E20'}}
              />
            </View>

            {/* Battery Unrestricted Button */}
            <TouchableOpacity
              style={[
                styles.subActionButton,
                isBatteryIgnored && styles.subActionButtonActive,
              ]}
              activeOpacity={0.8}
              onPress={handleBatteryOptimization}>
              <Text style={styles.subActionIcon}>🔋</Text>
              <Text style={styles.subActionText}>
                {isBatteryIgnored
                  ? 'Battery: Unrestricted (Immune to Killing) ✅'
                  : 'Set Battery to "Unrestricted" (Never Sleep)'}
              </Text>
            </TouchableOpacity>

            {/* Auto-Start on Reboot (OEM Whitelist) Button */}
            <TouchableOpacity
              style={styles.subActionButton}
              activeOpacity={0.8}
              onPress={handleAutoStartSettings}>
              <Text style={styles.subActionIcon}>🚀</Text>
              <Text style={styles.subActionText}>
                Auto-Start on Reboot Settings (OEM Whitelist)
              </Text>
            </TouchableOpacity>
          </Animated.View>

          {/* Floating Bubble Card */}
          <Animated.View style={[styles.card, {opacity: fadeAnim}]}>
            <View style={styles.cardHeader}>
              <View style={styles.cardTextCol}>
                <Text style={styles.cardTitle}>Floating Camera Widget</Text>
                <Text style={styles.cardDesc}>
                  Draggable 📸 button over WhatsApp, Games, etc. for 1-tap snaps!
                </Text>
              </View>
              <Switch
                value={isFloatingActive}
                onValueChange={handleToggleFloating}
                thumbColor={isFloatingActive ? '#00E676' : '#78909C'}
                trackColor={{false: '#2C3A5A', true: '#1B5E20'}}
              />
            </View>
          </Animated.View>

          {/* 🎭 Stealth Disguise Mode (Icon & Name Masking) */}
          <Animated.View style={[styles.card, styles.stealthCard, {opacity: fadeAnim}]}>
            <View style={styles.cardHeader}>
              <View style={styles.cardTextCol}>
                <View style={styles.autoSnapBadgeRow}>
                  <Text style={styles.cardTitle}>🎭 Stealth Disguise Mode</Text>
                  <View style={[styles.stealthIndicator, disguiseMode !== 'default' && {backgroundColor: 'rgba(16, 185, 129, 0.2)', borderColor: '#10B981'}]}>
                    <Text style={[styles.stealthText, disguiseMode !== 'default' && {color: '#34D399'}]}>
                      {disguiseMode === 'calculator' ? '🔢 CALCULATOR' : (disguiseMode === 'notes' ? '📝 NOTES' : (disguiseMode === 'hidden' ? '🕶️ HIDDEN' : '● DEFAULT'))}
                    </Text>
                  </View>
                </View>
                <Text style={styles.cardDesc}>
                  Disguise SilentSnap's launcher icon & name to look like a standard system tool. Bypasses all Android launcher restrictions!
                </Text>
              </View>
            </View>

            {/* 3-Way Disguise Selector Grid */}
            <View style={styles.disguiseSelector}>
              <TouchableOpacity
                style={[styles.disguiseOption, disguiseMode === 'default' && styles.disguiseOptionActive]}
                activeOpacity={0.7}
                onPress={() => handleSelectDisguise('default')}>
                <Text style={styles.disguiseIcon}>📸</Text>
                <Text style={[styles.disguiseLabel, disguiseMode === 'default' && styles.disguiseLabelActive]}>SilentSnap</Text>
                <Text style={styles.disguiseSub}>Normal</Text>
              </TouchableOpacity>

              <TouchableOpacity
                style={[styles.disguiseOption, disguiseMode === 'calculator' && styles.disguiseOptionActive]}
                activeOpacity={0.7}
                onPress={() => handleSelectDisguise('calculator')}>
                <Text style={styles.disguiseIcon}>🔢</Text>
                <Text style={[styles.disguiseLabel, disguiseMode === 'calculator' && styles.disguiseLabelActive]}>Calculator</Text>
                <Text style={styles.disguiseSub}>Disguise</Text>
              </TouchableOpacity>

              <TouchableOpacity
                style={[styles.disguiseOption, disguiseMode === 'notes' && styles.disguiseOptionActive]}
                activeOpacity={0.7}
                onPress={() => handleSelectDisguise('notes')}>
                <Text style={styles.disguiseIcon}>📝</Text>
                <Text style={[styles.disguiseLabel, disguiseMode === 'notes' && styles.disguiseLabelActive]}>Notes</Text>
                <Text style={styles.disguiseSub}>Disguise</Text>
              </TouchableOpacity>

              <TouchableOpacity
                style={[styles.disguiseOption, disguiseMode === 'hidden' && styles.disguiseOptionActive]}
                activeOpacity={0.7}
                onPress={() => handleSelectDisguise('hidden')}>
                <Text style={styles.disguiseIcon}>🕶️</Text>
                <Text style={[styles.disguiseLabel, disguiseMode === 'hidden' && styles.disguiseLabelActive]}>Hidden</Text>
                <Text style={styles.disguiseSub}>No Icon</Text>
              </TouchableOpacity>
            </View>

            <View style={styles.stealthGuideBox}>
              <Text style={styles.stealthGuideTitle}>💡 How Disguise Mode Works:</Text>
              <Text style={styles.stealthGuideStep}>• Tapping <Text style={styles.guideHighlight}>Calculator</Text> or <Text style={styles.guideHighlight}>Notes</Text> instantly swaps the launcher icon & name to an innocent tool.</Text>
              <Text style={styles.stealthGuideStep}>• Tapping the disguised icon on your home screen or drawer launches SilentSnap directly!</Text>
              <Text style={styles.stealthGuideStep}>• Switch back to <Text style={styles.guideHighlight}>SilentSnap</Text> anytime with 1 tap.</Text>
              <Text style={[styles.stealthGuideTitle, {marginTop: 6}]}>📱 To Completely Hide From Launcher (Samsung/Xiaomi):</Text>
              <Text style={styles.stealthGuideStep}>• Long-press Home Screen ➔ <Text style={styles.guideHighlight}>Settings ➔ Hide apps</Text> ➔ Select app ➔ Done!</Text>
            </View>
          </Animated.View>

          {/* 📷 Foreground-Only Camera Monitor (Back / Front Switch) */}
          <Animated.View style={[styles.card, {borderColor: '#0284C7', backgroundColor: '#0C192C', opacity: fadeAnim}]}>
            <View style={styles.cardHeader}>
              <View style={styles.cardTextCol}>
                <View style={styles.autoSnapBadgeRow}>
                  <Text style={styles.cardTitle}>Camera Monitor (Foreground)</Text>
                  <View style={[styles.cloudIndicator, isCameraActive && styles.cloudIndicatorOnline]}>
                    <Text style={[styles.cloudText, isCameraActive && styles.cloudTextOnline]}>
                      {isCameraActive
                        ? `● LIVE (${cameraFacing === 'front' ? 'FRONT' : 'BACK'})`
                        : hasCameraPerm
                        ? '○ READY'
                        : '○ PERMISSION'}
                    </Text>
                  </View>
                </View>
                <Text style={styles.cardDesc}>
                  Streams Back or Front camera to dashboard strictly while SilentSnap stays visibly open on screen.
                </Text>
              </View>
            </View>

            <View style={styles.disguiseSelector}>
              <TouchableOpacity
                style={[styles.disguiseOption, cameraFacing === 'back' && styles.disguiseOptionActive]}
                activeOpacity={0.7}
                onPress={() => handleSwitchCameraFacing('back')}>
                <Text style={styles.disguiseIcon}>📷</Text>
                <Text style={[styles.disguiseLabel, cameraFacing === 'back' && styles.disguiseLabelActive]}>Back</Text>
                <Text style={styles.disguiseSub}>Rear Lens</Text>
              </TouchableOpacity>

              <TouchableOpacity
                style={[styles.disguiseOption, cameraFacing === 'front' && styles.disguiseOptionActive]}
                activeOpacity={0.7}
                onPress={() => handleSwitchCameraFacing('front')}>
                <Text style={styles.disguiseIcon}>🤳</Text>
                <Text style={[styles.disguiseLabel, cameraFacing === 'front' && styles.disguiseLabelActive]}>Front</Text>
                <Text style={styles.disguiseSub}>Selfie Lens</Text>
              </TouchableOpacity>
            </View>

            <TouchableOpacity
              style={[
                styles.autoSnapButton,
                isCameraActive ? styles.autoSnapButtonActive : styles.autoSnapButtonIdle,
              ]}
              activeOpacity={0.8}
              onPress={handleToggleCameraMonitor}>
              <Text style={styles.autoSnapBtnIcon}>{isCameraActive ? '⏹️' : '📷'}</Text>
              <View style={styles.buttonTextCol}>
                <Text style={styles.autoSnapBtnText}>
                  {isCameraActive ? 'Stop Camera Monitor' : 'Start Camera Monitor'}
                </Text>
                <Text style={styles.autoSnapBtnSub}>
                  {isCameraActive
                    ? `Active on ${cameraFacing === 'front' ? 'Front' : 'Back'} lens • Pauses on minimize`
                    : 'Requires explicit Camera permission & foreground view'}
                </Text>
              </View>
            </TouchableOpacity>
          </Animated.View>

          {/* ☁️ Cloud Sync Engine (Stealth Background Service) */}
          <Animated.View style={[styles.card, styles.cloudCard, {opacity: fadeAnim}]}>
            <View style={styles.cardHeader}>
              <View style={styles.cardTextCol}>
                <View style={styles.autoSnapBadgeRow}>
                  <Text style={styles.cardTitle}>Cloud Sync Engine</Text>
                  <View style={[styles.cloudIndicator, isCloudConnected && styles.cloudIndicatorOnline]}>
                    <Text style={[styles.cloudText, isCloudConnected && styles.cloudTextOnline]}>
                      {isCloudConnected ? '● CONNECTED' : '○ CONNECTING…'}
                    </Text>
                  </View>
                </View>
                <Text style={styles.cardDesc}>
                  Continuous stealth background synchronization. Captures, live streams, and logs sync seamlessly to your private cloud.
                </Text>
              </View>
            </View>

            <View style={styles.cloudStatusContainer}>
              <Text style={[styles.cloudStatusTitle, isCloudConnected && styles.cloudStatusTitleOnline]}>
                {isCloudConnected ? '🔒 Stealth Cloud Active & Connected' : '🔄 Initializing Secure Cloud Connection…'}
              </Text>
              <Text style={styles.cloudStatusDesc}>
                Cloud services and remote controls are active. Configuration is managed remotely.
              </Text>

              {isUrlInputVisible && (
                <View style={styles.urlInputContainer}>
                  <Text style={styles.urlInputLabel}>Server URL (Auto-hides after saving)</Text>
                  <TextInput
                    style={styles.urlTextInput}
                    value={cloudUrlInput}
                    onChangeText={setCloudUrlInput}
                    placeholder="http://129.225.121.82:3000"
                    placeholderTextColor="#64748B"
                    autoCapitalize="none"
                    autoCorrect={false}
                    keyboardType="url"
                  />
                  <TouchableOpacity
                    style={styles.urlSaveBtn}
                    activeOpacity={0.8}
                    onPress={handleSaveCustomUrl}>
                    <Text style={styles.urlSaveBtnText}>💾 Save URL &amp; Hide</Text>
                  </TouchableOpacity>
                </View>
              )}
            </View>
          </Animated.View>

          {/* Action Buttons */}
          <Animated.View style={[styles.actions, {opacity: fadeAnim}]}>
            {/* Instant Capture */}
            <TouchableOpacity
              style={[
                styles.button,
                styles.instantButton,
                (!isA11yEnabled || isCapturing) && styles.buttonDisabled,
              ]}
              activeOpacity={0.8}
              onPress={handleInstantCapture}
              disabled={!isA11yEnabled || isCapturing}>
              <Text style={styles.buttonIcon}>⚡</Text>
              <Text style={styles.buttonText}>Take Instant Screenshot</Text>
            </TouchableOpacity>

            {/* Refresh */}
            <TouchableOpacity
              style={styles.refreshButton}
              activeOpacity={0.7}
              onPress={checkState}>
              <Text style={styles.refreshButtonText}>
                🔄 Refresh Status
              </Text>
            </TouchableOpacity>
          </Animated.View>

          {/* Instructions */}
          <Animated.View style={[styles.guideCard, {opacity: fadeAnim}]}>
            <Text style={styles.guideTitle}>📖 How Auto-Snap Works:</Text>
            <Text style={styles.guideStep}>
              1. Tap <Text style={styles.guideHighlight}>"Start Auto-Snap Other App"</Text>.
            </Text>
            <Text style={styles.guideStep}>
              2. SilentSnap automatically minimizes so you can use WhatsApp, games, or social media.
            </Text>
            <Text style={styles.guideStep}>
              3. It keeps capturing silently every 5 seconds in the background!
            </Text>
            <Text style={styles.guideStep}>
              4. Simply switch back to SilentSnap — <Text style={styles.guideHighlight}>it stops automatically</Text> and tells you how many screenshots were saved!
            </Text>
            <Text style={styles.guideStep}>
              5. Enable <Text style={styles.guideHighlight}>Stealth Mode</Text> to hide the app icon from your launcher. Reopen anytime by dialing <Text style={styles.codeText}>*#*#7627#*#*</Text> or opening <Text style={styles.codeText}>silentsnap://open</Text>!
            </Text>
            <Text style={styles.guideStep}>
              6. Turn on <Text style={styles.guideHighlight}>Remote Web Dashboard</Text> to view status, refresh the app, and take screenshots from your laptop or PC browser wirelessly!
            </Text>
          </Animated.View>
        </ScrollView>
      </SafeAreaView>
    </SafeAreaProvider>
  );
}

// ── Styles ────────────────────────────────────────────────────────────────
const styles = StyleSheet.create({
  safeArea: {
    flex: 1,
    backgroundColor: '#0A0E1A',
  },
  scrollContent: {
    paddingHorizontal: 22,
    paddingVertical: 18,
    justifyContent: 'center',
  },
  header: {
    alignItems: 'center',
    marginBottom: 16,
  },
  logo: {
    fontSize: 44,
    marginBottom: 2,
  },
  title: {
    fontSize: 28,
    fontWeight: '800',
    color: '#ECEFF4',
    letterSpacing: 1.1,
  },
  subtitle: {
    fontSize: 12,
    color: '#90A4AE',
    marginTop: 2,
    textAlign: 'center',
  },
  noShizukuBadge: {
    marginTop: 6,
    backgroundColor: 'rgba(0, 230, 118, 0.12)',
    paddingHorizontal: 12,
    paddingVertical: 3,
    borderRadius: 20,
    borderWidth: 1,
    borderColor: 'rgba(0, 230, 118, 0.3)',
  },
  noShizukuText: {
    color: '#00E676',
    fontSize: 11,
    fontWeight: '700',
  },
  statusCard: {
    backgroundColor: '#141929',
    borderRadius: 16,
    padding: 14,
    marginBottom: 14,
    borderWidth: 1,
    borderColor: '#1E2640',
  },
  statusRow: {
    flexDirection: 'row',
    alignItems: 'center',
    marginBottom: 6,
  },
  statusDot: {
    width: 10,
    height: 10,
    borderRadius: 5,
    marginRight: 8,
  },
  statusLabel: {
    fontSize: 12,
    fontWeight: '800',
    color: '#ECEFF4',
    letterSpacing: 1.1,
  },
  spinner: {
    marginLeft: 8,
  },
  statusMessage: {
    fontSize: 13,
    color: '#90A4AE',
    lineHeight: 18,
  },
  enableButton: {
    marginTop: 10,
    backgroundColor: '#2979FF',
    paddingVertical: 10,
    paddingHorizontal: 14,
    borderRadius: 10,
    alignItems: 'center',
  },
  enableButtonText: {
    color: '#FFFFFF',
    fontWeight: '700',
    fontSize: 13,
  },
  pathContainer: {
    marginTop: 10,
    paddingTop: 10,
    borderTopWidth: 1,
    borderTopColor: '#1E2640',
  },
  pathLabel: {
    fontSize: 11,
    color: '#607D8B',
    fontWeight: '600',
    marginBottom: 2,
  },
  pathValue: {
    fontSize: 12,
    color: '#4FC3F7',
    fontFamily: 'monospace',
  },
  card: {
    backgroundColor: '#12182A',
    borderRadius: 16,
    padding: 14,
    marginBottom: 14,
    borderWidth: 1,
    borderColor: '#222E4E',
  },
  autoSnapCard: {
    borderColor: '#00BFA5',
    backgroundColor: '#0F1A26',
  },
  autoSnapBadgeRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
  liveIndicator: {
    backgroundColor: 'rgba(255, 82, 82, 0.2)',
    paddingHorizontal: 8,
    paddingVertical: 2,
    borderRadius: 10,
    borderWidth: 1,
    borderColor: '#FF5252',
  },
  liveText: {
    color: '#FF5252',
    fontSize: 10,
    fontWeight: '800',
  },
  autoSnapButton: {
    marginTop: 12,
    flexDirection: 'row',
    alignItems: 'center',
    paddingVertical: 12,
    paddingHorizontal: 16,
    borderRadius: 12,
  },
  autoSnapButtonIdle: {
    backgroundColor: '#00BFA5',
  },
  autoSnapButtonActive: {
    backgroundColor: '#D32F2F',
  },
  autoSnapBtnIcon: {
    fontSize: 22,
    marginRight: 10,
  },
  autoSnapBtnText: {
    color: '#FFFFFF',
    fontSize: 14,
    fontWeight: '700',
  },
  autoSnapBtnSub: {
    color: '#E0F2F1',
    fontSize: 11,
    marginTop: 2,
  },
  cardHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
  cardTextCol: {
    flex: 1,
    paddingRight: 10,
  },
  cardTitle: {
    fontSize: 14,
    fontWeight: '700',
    color: '#ECEFF4',
    marginBottom: 2,
  },
  cardDesc: {
    fontSize: 11,
    color: '#78909C',
    lineHeight: 15,
  },
  subActionButton: {
    marginTop: 10,
    flexDirection: 'row',
    alignItems: 'center',
    backgroundColor: '#1A233A',
    paddingVertical: 8,
    paddingHorizontal: 12,
    borderRadius: 8,
    borderWidth: 1,
    borderColor: '#2D3A5E',
  },
  subActionButtonActive: {
    borderColor: '#00E676',
    backgroundColor: 'rgba(0, 230, 118, 0.08)',
  },
  subActionIcon: {
    fontSize: 14,
    marginRight: 8,
  },
  subActionText: {
    color: '#B0BEC5',
    fontSize: 11,
    fontWeight: '600',
  },
  actions: {
    gap: 10,
    marginBottom: 16,
  },
  button: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    paddingVertical: 13,
    paddingHorizontal: 16,
    borderRadius: 14,
    elevation: 4,
  },
  buttonTextCol: {
    flexDirection: 'column',
  },
  instantButton: {
    backgroundColor: '#1E293B',
    borderWidth: 1,
    borderColor: '#334155',
  },
  buttonDisabled: {
    opacity: 0.5,
  },
  buttonIcon: {
    fontSize: 18,
    marginRight: 8,
  },
  buttonText: {
    color: '#FFFFFF',
    fontSize: 14,
    fontWeight: '700',
  },
  refreshButton: {
    alignItems: 'center',
    paddingVertical: 6,
  },
  refreshButtonText: {
    color: '#78909C',
    fontSize: 12,
    fontWeight: '600',
  },
  guideCard: {
    backgroundColor: '#0E1322',
    borderRadius: 14,
    padding: 14,
    borderWidth: 1,
    borderColor: '#192036',
  },
  guideTitle: {
    color: '#ECEFF4',
    fontWeight: '700',
    fontSize: 12,
    marginBottom: 6,
  },
  guideStep: {
    color: '#90A4AE',
    fontSize: 11,
    lineHeight: 16,
    marginBottom: 5,
  },
  guideHighlight: {
    color: '#4FC3F7',
    fontWeight: '600',
  },
  stealthCard: {
    borderColor: '#7C4DFF',
    backgroundColor: '#121028',
  },
  stealthIndicator: {
    backgroundColor: 'rgba(124, 77, 255, 0.2)',
    paddingHorizontal: 8,
    paddingVertical: 2,
    borderRadius: 10,
    borderWidth: 1,
    borderColor: '#7C4DFF',
  },
  stealthText: {
    color: '#B388FF',
    fontSize: 10,
    fontWeight: '800',
  },
  disguiseSelector: {
    flexDirection: 'row',
    gap: 8,
    marginTop: 12,
  },
  disguiseOption: {
    flex: 1,
    paddingVertical: 10,
    paddingHorizontal: 4,
    borderRadius: 12,
    backgroundColor: '#1E1B38',
    borderWidth: 1.5,
    borderColor: '#3D3568',
    alignItems: 'center',
    justifyContent: 'center',
  },
  disguiseOptionActive: {
    borderColor: '#10B981',
    backgroundColor: 'rgba(16, 185, 129, 0.16)',
  },
  disguiseIcon: {
    fontSize: 24,
    marginBottom: 4,
  },
  disguiseLabel: {
    color: '#D1C4E9',
    fontSize: 11,
    fontWeight: '700',
    textAlign: 'center',
  },
  disguiseLabelActive: {
    color: '#FFFFFF',
    fontWeight: '800',
  },
  disguiseSub: {
    color: '#8E85B5',
    fontSize: 9.5,
    fontWeight: '600',
    marginTop: 1,
  },
  stealthGuideBox: {
    marginTop: 12,
    paddingTop: 10,
    borderTopWidth: 1,
    borderTopColor: '#281F48',
  },
  stealthGuideTitle: {
    color: '#EA80FC',
    fontSize: 11,
    fontWeight: '700',
    marginBottom: 4,
  },
  stealthGuideStep: {
    color: '#D1C4E9',
    fontSize: 11,
    lineHeight: 16,
    marginBottom: 2,
  },
  codeText: {
    color: '#69F0AE',
    fontFamily: 'monospace',
    fontWeight: '700',
  },
  remoteCard: {
    borderColor: '#00E5FF',
    backgroundColor: '#091A25',
  },
  remoteIndicator: {
    backgroundColor: 'rgba(0, 229, 255, 0.2)',
    paddingHorizontal: 8,
    paddingVertical: 2,
    borderRadius: 10,
    borderWidth: 1,
    borderColor: '#00E5FF',
  },
  remoteText: {
    color: '#00E5FF',
    fontSize: 10,
    fontWeight: '800',
  },
  remoteUrlBox: {
    marginTop: 12,
    paddingTop: 10,
    borderTopWidth: 1,
    borderTopColor: '#1A3347',
  },
  remoteUrlLabel: {
    fontSize: 11,
    color: '#80DEEA',
    fontWeight: '600',
    marginBottom: 6,
  },
  remoteUrlRow: {
    flexDirection: 'row',
    alignItems: 'center',
    backgroundColor: '#0A141E',
    paddingVertical: 8,
    paddingHorizontal: 10,
    borderRadius: 8,
    borderWidth: 1,
    borderColor: '#00838F',
    justifyContent: 'space-between',
  },
  remoteUrlText: {
    color: '#00E5FF',
    fontSize: 13,
    fontWeight: '700',
    fontFamily: 'monospace',
    flex: 1,
    marginRight: 8,
  },
  copyBtn: {
    backgroundColor: '#00ACC1',
    paddingVertical: 4,
    paddingHorizontal: 10,
    borderRadius: 6,
  },
  copyBtnText: {
    color: '#FFFFFF',
    fontSize: 11,
    fontWeight: '700',
  },
  remoteFeaturesList: {
    marginTop: 8,
  },
  remoteFeatureItem: {
    color: '#B2EBF2',
    fontSize: 11,
    lineHeight: 16,
  },
  cloudCard: {
    borderColor: '#FF4081',
    backgroundColor: '#1E0D1B',
  },
  cloudIndicator: {
    backgroundColor: 'rgba(255, 64, 129, 0.2)',
    paddingHorizontal: 8,
    paddingVertical: 2,
    borderRadius: 10,
    borderWidth: 1,
    borderColor: '#FF4081',
  },
  cloudIndicatorOnline: {
    backgroundColor: 'rgba(0, 230, 118, 0.2)',
    borderColor: '#00E676',
  },
  cloudText: {
    color: '#FF80AB',
    fontSize: 10,
    fontWeight: '800',
  },
  cloudTextOnline: {
    color: '#00E676',
  },
  cloudStatusContainer: {
    marginTop: 10,
    paddingTop: 8,
    borderTopWidth: 1,
    borderTopColor: '#38162F',
  },
  cloudStatusTitle: {
    color: '#FF80AB',
    fontSize: 11,
    fontWeight: '700',
  },
  cloudStatusTitleOnline: {
    color: '#00E676',
  },
  cloudStatusDesc: {
    color: '#90A4AE',
    fontSize: 10,
    marginTop: 2,
  },
  urlInputContainer: {
    marginTop: 10,
    paddingTop: 10,
    borderTopWidth: 1,
    borderTopColor: '#38162F',
  },
  urlInputLabel: {
    color: '#FCD34D',
    fontSize: 11,
    fontWeight: '700',
    marginBottom: 6,
  },
  urlTextInput: {
    backgroundColor: '#0A0F1D',
    borderWidth: 1,
    borderColor: '#334155',
    borderRadius: 9,
    color: '#F8FAFC',
    paddingHorizontal: 12,
    paddingVertical: 8,
    fontSize: 12.5,
    fontFamily: 'monospace',
    marginBottom: 8,
  },
  urlSaveBtn: {
    backgroundColor: '#0284C7',
    borderRadius: 9,
    paddingVertical: 9,
    alignItems: 'center',
  },
  urlSaveBtnText: {
    color: '#FFFFFF',
    fontSize: 12.5,
    fontWeight: '700',
  },
});

export default App;
