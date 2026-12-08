// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager

/** 実行時権限（BLUETOOTH_CONNECT / BLUETOOTH_SCAN）を持っているか。未付与で Bluetooth API を呼ぶと落ちる。 */
fun hasBluetoothConnect(ctx: Context): Boolean =
    ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

fun hasBluetoothScan(ctx: Context): Boolean =
    ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
