# JNI resolves these instance callbacks by their original names.
-keep class net.x8max.player.AirReceiver {
    native <methods>;
    private void packet(int,java.nio.ByteBuffer,long);
    private void geometry(int,int,int,int,int,int);
    private void sessionEnded();
    private void flushAudio();
    private float getVolumeDb();
    private void offerRemote(long,byte[],int,java.lang.String,java.lang.String);
    private void endRemote(long);
    private void setVolumeDb(float);
}
