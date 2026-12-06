package android.widget;
@SuppressWarnings("all")
public class CompoundButton extends Button {
public CompoundButton(android.content.Context c){super(c);} public boolean isChecked(){return false;} public void setChecked(boolean c){} public void setOnCheckedChangeListener(OnCheckedChangeListener l){} public interface OnCheckedChangeListener { void onCheckedChanged(CompoundButton b, boolean c); }
}
