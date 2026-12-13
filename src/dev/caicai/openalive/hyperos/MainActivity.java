package dev.caicai.openalive.hyperos;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** v2.8 animation-polish notice page. */
public final class MainActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(16, 18, 24));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("OpenAlive 澎湃息屏桥 v2.8（动画优化版）");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        root.addView(title);

        TextView body = new TextView(this);
        body.setTextColor(Color.rgb(210, 215, 225));
        body.setTextSize(16);
        body.setLineSpacing(0, 1.35f);
        body.setPadding(0, pad / 2, 0, 0);
        body.setText(
            "这一版优化息屏/开屏动画：\n\n"
            + "· 息屏桥接：恢复 Alive 息屏显示\n"
            + "· 藏官方时钟/右上角电量：关屏瞬间同步藏，不再拖两秒\n"
            + "· 按电源键关屏：保留锁屏到息屏连贯动画，过渡更顺\n"
            + "· 锁屏/息屏通知：系统原生，没有堆叠、没有空玻璃条\n"
            + "· 锁屏到桌面：不碰\n\n"
            + "LSPosed 作用域必须同时勾选「系统界面」和「息屏显示」。\n"
            + "覆盖安装后重启手机，或杀系统界面/息屏进程。\n\n"
            + "验证日志（Termux）：\n"
            + "su -c 'logcat -d -s OpenAliveHyperOS | tail -20'\n\n"
            + "应看到 module loaded v2.8 in com.android.systemui\n"
            + "和 module loaded v2.8 in com.miui.aod，\n"
            + "关屏时 scene mode=0 ... animate=true。");
        root.addView(body);
        setContentView(scroll);
    }
}
