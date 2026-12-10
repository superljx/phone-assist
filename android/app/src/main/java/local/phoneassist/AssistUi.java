package local.phoneassist;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Consumer;

final class AssistUi {
    static final int PAPER = 0xfff7f6ef;
    static final int CARD = 0xfffffefa;
    static final int INK = 0xff182f28;
    static final int MUTED = 0xff52655d;
    static final int LINE = 0xffd9e1d6;
    static final int FOREST = 0xff184936;
    static final int MINT = 0xffbfe4c9;
    static final int PALE = 0xffe8f2e8;
    static final int DANGER = 0xff9c312b;
    static final int VIEWER = 0xff112820;
    static final int STAGE = 0xff091a15;
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface MONO = Typeface.MONOSPACE;

    enum Action { PRIMARY, SECONDARY, STOP, STOP_DARK }

    private final Context context;

    AssistUi(Context context) { this.context = context; }

    int dp(int value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }

    LinearLayout column() {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    void space(LinearLayout layout, int height) {
        layout.addView(new View(context), 1, dp(height));
    }

    void pad(View view, int horizontal, int vertical) {
        view.setPadding(dp(horizontal), dp(vertical), dp(horizontal), dp(vertical));
    }

    GradientDrawable surface(int fill, int radius, int stroke) {
        GradientDrawable result = new GradientDrawable();
        result.setColor(fill);
        result.setCornerRadius(dp(radius));
        if (stroke != 0) result.setStroke(dp(1), stroke);
        return result;
    }

    LinearLayout card(LinearLayout parent) {
        LinearLayout card = column();
        card.setBackground(surface(CARD, 20, LINE));
        pad(card, 16, 15);
        parent.addView(card, -1, -2);
        return card;
    }

    TextView text(String value, int size, int color) {
        TextView text = new TextView(context);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        text.setLineSpacing(dp(2), 1f);
        return text;
    }

    TextView text(LinearLayout parent, String value, int size, int color) {
        TextView text = text(value, size, color);
        parent.addView(text, -1, -2);
        return text;
    }

    TextView heading(LinearLayout parent, String value, int size, int color) {
        TextView text = text(parent, value, size, color);
        text.setTypeface(MEDIUM);
        text.setAccessibilityHeading(true);
        return text;
    }

    TextView caption(LinearLayout parent, String value, int color) {
        TextView text = text(parent, value, 12, color);
        text.setTypeface(MONO);
        text.setLetterSpacing(0.10f);
        return text;
    }

    void section(LinearLayout parent, String number, String title, String description) {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.TOP);
        parent.addView(row, -1, -2);
        TextView badge = text(number, 12, FOREST);
        badge.setTypeface(MONO);
        badge.setGravity(Gravity.CENTER);
        pad(badge, 8, 5);
        badge.setBackground(surface(PALE, 8, 0));
        badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(-2, -2);
        badgeParams.setMarginEnd(dp(10));
        row.addView(badge, badgeParams);
        LinearLayout copy = column();
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        heading(copy, title, 18, INK);
        text(copy, description, 14, MUTED);
    }

    EditText field(LinearLayout parent, TextView caption, String hint, String initial, int type,
                   Consumer<String> changed) {
        EditText field = new EditText(context);
        field.setId(View.generateViewId());
        if (caption != null) caption.setLabelFor(field.getId());
        field.setInputType(InputType.TYPE_CLASS_TEXT | type);
        field.setSingleLine(true);
        field.setTextSize(16);
        field.setTextColor(INK);
        field.setHintTextColor(MUTED);
        field.setHint(hint);
        field.setText(initial);
        field.setMinHeight(dp(52));
        pad(field, 13, 10);
        field.setBackground(surface(PAPER, 12, LINE));
        field.setOnFocusChangeListener((v, focused) ->
                field.setBackground(surface(PAPER, 12, focused ? FOREST : LINE)));
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                changed.accept(s.toString());
            }
            @Override public void afterTextChanged(Editable s) { }
        });
        parent.addView(field, -1, -2);
        return field;
    }

    Button button(LinearLayout parent, String value, Action kind, Runnable action) {
        int background = switch (kind) {
            case PRIMARY -> FOREST;
            case SECONDARY -> PALE;
            case STOP -> 0xffffece8;
            case STOP_DARK -> 0xff382a27;
        };
        int foreground = switch (kind) {
            case PRIMARY -> CARD;
            case SECONDARY -> FOREST;
            case STOP -> DANGER;
            case STOP_DARK -> 0xffffc5bd;
        };
        int outline = switch (kind) {
            case STOP -> 0xffedc9c2;
            case STOP_DARK -> 0xff6b4b43;
            default -> 0;
        };
        Button button = new Button(context);
        button.setAllCaps(false);
        button.setText(value);
        button.setTextSize(16);
        button.setTypeface(MEDIUM);
        button.setMinHeight(dp(50));
        button.setMinimumHeight(dp(50));
        button.setStateListAnimator(null);
        button.setTextColor(new ColorStateList(
                new int[][]{ new int[]{ -android.R.attr.state_enabled }, new int[]{} },
                new int[]{ kind == Action.PRIMARY ? 0xffd1e2d5 : MUTED, foreground }));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(
                kind == Action.PRIMARY || kind == Action.STOP_DARK ? 0x38ffffff : 0x22184936),
                surface(background, 13, outline), null));
        button.setOnFocusChangeListener((v, focused) -> button.setForeground(focused
                ? surface(0, 13, kind == Action.PRIMARY || kind == Action.STOP_DARK ? MINT : FOREST) : null));
        pad(button, 14, 10);
        button.setOnClickListener(v -> action.run());
        parent.addView(button, -1, -2);
        return button;
    }

    TextView tag(LinearLayout parent, String value, boolean active) {
        TextView tag = text(value, 13, FOREST);
        tag.setTypeface(MEDIUM);
        tag.setBackground(surface(active ? MINT : PALE, 12, 0));
        pad(tag, 10, 4);
        parent.addView(tag, -2, -2);
        return tag;
    }
}
