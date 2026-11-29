package android.media;
public class AudioRecord {
  public AudioRecord(int s,int r,int c,int f,int b){throw new RuntimeException();}
  public static int getMinBufferSize(int r,int c,int f){throw new RuntimeException();}
  public boolean setPreferredDevice(AudioDeviceInfo d){throw new RuntimeException();}
  public AudioDeviceInfo getRoutedDevice(){throw new RuntimeException();}
  public void startRecording(){throw new RuntimeException();}
  public int read(byte[] b,int o,int n){throw new RuntimeException();}
  public int getState(){throw new RuntimeException();}
  public int getRecordingState(){throw new RuntimeException();}
  public void stop(){throw new RuntimeException();}
  public void release(){throw new RuntimeException();}
}
