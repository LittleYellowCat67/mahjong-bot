package android.text;
@SuppressWarnings("all")
public interface InputFilter  {
CharSequence filter(CharSequence s,int a,int b,Spanned d,int c,int e); class LengthFilter implements InputFilter { public LengthFilter(int m){} public CharSequence filter(CharSequence s,int a,int b,Spanned d,int c,int e){return null;} }
}
