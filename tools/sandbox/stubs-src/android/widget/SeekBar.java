package android.widget;
@SuppressWarnings("all")
public class SeekBar extends android.view.View {
public SeekBar(android.content.Context c){super(c);} public void setMax(int m){} public void setProgress(int p){} public int getProgress(){return 0;} public void setMin(int m){} public void setOnSeekBarChangeListener(OnSeekBarChangeListener l){} public interface OnSeekBarChangeListener { void onProgressChanged(SeekBar s,int p,boolean f); void onStartTrackingTouch(SeekBar s); void onStopTrackingTouch(SeekBar s); }
}
