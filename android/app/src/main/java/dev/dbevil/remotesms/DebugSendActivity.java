package dev.dbevil.remotesms;

import android.app.Activity;
import android.os.Bundle;

public class DebugSendActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SmsPayload payload = new SmsPayload(
                "短信接收助手测试",
                "这是一封短信转发测试邮件，用于确认邮件通道是否正常。",
                System.currentTimeMillis(),
                -1
        );
        if (LocalMessageStore.add(getApplicationContext(), payload)) {
            EmailForwarder.forwardIncoming(getApplicationContext(), payload, "debug");
        }
        finish();
    }
}
