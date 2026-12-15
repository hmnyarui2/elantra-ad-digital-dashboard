package kr.hmnya.gauge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/** 설치 확인 창 띄우기 + 설치 끝나면 앱 다시 켜기 */
public final class UpdateReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent i) {
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(i.getAction())) {
            Intent m = new Intent(ctx, MainActivity.class);
            m.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(m);
            return;
        }
        int s = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
        if (s == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(confirm);
            }
        } else if (s != PackageInstaller.STATUS_SUCCESS) {
            String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Updater.status = "업데이트 실패" + (msg == null ? "" : ": " + msg);
        }
    }
}
