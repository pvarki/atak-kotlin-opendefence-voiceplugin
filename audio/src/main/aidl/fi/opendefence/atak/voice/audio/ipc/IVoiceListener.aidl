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
    // Faults.
    const int FAULT_MIC_PERMISSION = 1;
    const int FAULT_CAPTURE = 2;
    const int FAULT_BLUETOOTH_OFF = 3;
    // The service could not start its microphone foreground service.
    const int FAULT_NOT_FOREGROUND = 4;

    // One encoded 20 ms frame of the operator's voice; an empty one with last = true ends the burst.
    void onTx(in byte[] opus, boolean last);
    void onPtt(int state);
    void onPttDevice(String name, String address, boolean connected);
    void onFault(int code);
}
