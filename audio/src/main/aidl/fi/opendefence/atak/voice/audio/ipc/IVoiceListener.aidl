// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.ipc;

// The service's callbacks to the plugin (plan §2.4). One-way: the service never waits on the plugin.
oneway interface IVoiceListener {
    // PTT states, reported only by the transmit state machine.
    const int PTT_IDLE = 0;
    const int PTT_PERMIT = 1;
    const int PTT_TALKING = 2;
    const int PTT_DENIED = 3;
    const int PTT_TIMEOUT_WARNING = 4;
    // A press was taken and holds focus, its audio on its way: the voice client's key-up beacons. Not a PTT face.
    const int PTT_PRIMING = 5;
    // Faults.
    const int FAULT_MIC_PERMISSION = 1;
    const int FAULT_CAPTURE = 2;
    const int FAULT_BLUETOOTH_OFF = 3;
    // A press found the service out of its microphone foreground service.
    const int FAULT_NOT_FOREGROUND = 4;
    // Android refused the arm's microphone foreground service; the plugin binds anew for a service it can arm.
    const int FAULT_ARM_REFUSED = 5;
    // VOX's states (D5), at each change and at each attach.
    const int VOX_OFF = 0;
    const int VOX_NO_HEADSET = 1;
    const int VOX_ARMED = 2;
    const int VOX_OPEN = 3;
    const int VOX_PAUSED_CAP = 4;
    const int VOX_PAUSED_DUTY = 5;
    const int VOX_PAUSED_HEADSET = 6;
    const int VOX_PAUSED_MIC = 7;
    const int VOX_WAITING_NET = 8;
    const int VOX_NOT_ARMED = 9;
    const int VOX_PAUSED_USER = 10;
    // VOX listens, but other apps' audio keeps it from opening (D3's busy rule).
    const int VOX_HELD_BACK = 11;

    // One encoded 20 ms frame of the operator's voice; an empty one with last = true ends the burst.
    void onTx(in byte[] opus, boolean last);
    void onPtt(int state);
    void onPttDevice(String name, String address, boolean connected);
    void onFault(int code);
    void onVox(int state);
}
