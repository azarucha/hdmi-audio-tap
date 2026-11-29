package android.content;
public abstract class Context {
  public String getPackageName(){throw new RuntimeException();}
  public String getOpPackageName(){throw new RuntimeException();}
  public Context getApplicationContext(){throw new RuntimeException();}
}
