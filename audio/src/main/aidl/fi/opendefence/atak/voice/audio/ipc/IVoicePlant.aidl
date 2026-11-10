package fi.opendefence.atak.voice.audio.ipc;

import fi.opendefence.atak.voice.audio.ipc.IVoiceListener;

// The voice service's binder (plan §2.4), complete for v1. The plugin and the service ship in one APK, so it is
// never versioned. Every call passes CallerGate in GatedStub.onTransact first: the signer at attach, then the
// attached UID. No device-specific methods and no credential-typed parameters; the settings are the user's: setTones,
// their choice of PTT tones (plan B10), setVox (D5), setVoxSensitivity, VOX's one tuning knob, setVolumeKey (D5) and
// setHeadsetTalk.
interface IVoicePlant {
    // Keeps the whole tunnelled packet under Murmur's 1024-byte limit; play drops a larger one.
    const int MAX_OPUS_BYTES = 1000;
    // The only input ids pttDown and pttUp accept; the service drops any other.
    const String INPUT_SCREEN = "screen";
    const String INPUT_KEY = "key";

    // Signer check, death link, one listener only. Returns this attach's arm token: the plugin starts the service
    // with it (armIntent) while ATAK is in front, which puts the service in the microphone foreground service.
    byte[] attach(IVoiceListener l);
    // False on every drop, refusal, the root and no Speak (REV 7). False mid-transmit ends it with the deny tone.
    void setCanTalk(boolean canTalk);
    // Whether the permit, deny and warning tones play: the plugin's setting; off until it says otherwise.
    void setTones(boolean on);
    // INPUT_SCREEN or INPUT_KEY; releasing one input never releases another.
    void pttDown(String inputId);
    void pttUp(String inputId);
    // Incoming voice of one speaker session; dropped over MAX_OPUS_BYTES or while the playback queue is full.
    oneway void play(int session, in byte[] opus, boolean last);
    // A speaker keyed up and their audio is on its way: playback gets ready, at most once per PREPARE_GAP_MS.
    oneway void prepare();
    const int PREPARE_GAP_MS = 500;
    // How long a scan runs before it stops on its own, in milliseconds.
    const int PTT_SCAN_MS = 10000;
    // A scan reports at most this many devices, then stops: anyone in range can advertise a family's service or name.
    const int PTT_SCAN_MAX_FOUND = 16;
    // A scan for the BLE PTT devices the APK knows; each one found arrives as onPttDevice.
    void scanPtt(boolean on);
    // The one BLE PTT device whose reader is opened, by its address; null clears. Its edges stay inside the APK.
    void selectPtt(String address);
    // Voice activation (VOICE-ROADMAP §1.3): off lifts a pause, on never does. Reported through onVox.
    void setVox(boolean on);
    // VOX's sensitivity, from 0, the least sensitive, to VOX_SENSITIVITY_MAX, the most; any other value is refused.
    // The service starts at VOX_SENSITIVITY_DEFAULT.
    const int VOX_SENSITIVITY_MAX = 100;
    const int VOX_SENSITIVITY_DEFAULT = 50;
    void setVoxSensitivity(int position);
    // Volume up talks outside ATAK's window (VOICE-ROADMAP M11): on while the user's "Volume-up PTT" is on and ATAK is
    // not in front. It acts only while the service is armed and no call rings or runs; every attach starts with it off.
    void setVolumeKey(boolean on);
    // A Bluetooth headset's talk button talks (+XEVENT=TALK over HFP): on while the user's "Headset PTT" is on. It acts
    // only while the service is armed and no call rings or runs; every attach starts with it off.
    void setHeadsetTalk(boolean on);
}
