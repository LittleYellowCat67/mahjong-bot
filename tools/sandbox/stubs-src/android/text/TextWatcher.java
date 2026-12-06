package android.text;
@SuppressWarnings("all")
public interface TextWatcher  {
void beforeTextChanged(CharSequence s,int a,int b,int c); void onTextChanged(CharSequence s,int a,int b,int c); void afterTextChanged(Editable e);
}
