#!/bin/sh
# Stops the usual causes of Bluetooth drops on combo Wi-Fi/Bluetooth cards. Run with sudo, then reboot.
# Undo: delete the two files below.
set -eu
echo "options btusb enable_autosuspend=0" > /etc/modprobe.d/voltless-btusb.conf
mkdir -p /etc/NetworkManager/conf.d
printf '[connection]\nwifi.powersave = 2\n' > /etc/NetworkManager/conf.d/voltless-wifi-powersave.conf
echo "Done. Reboot to apply."
