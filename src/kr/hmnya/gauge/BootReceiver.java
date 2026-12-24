package kr.hmnya.gauge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 폰 재부팅 뒤에도 대기 서비스 다시 시작 (차 안에서 폰이 재부팅돼도 시동 켜면 게이지가 뜨게) */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(i.getAction())) WakeService.start(c);
    }
}
