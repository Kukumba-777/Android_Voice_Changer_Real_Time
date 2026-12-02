# The shared-memory bridge uses statically named JNI exports.
-keep class dev.avcrt.engine.rvc.live.LiveBridge { native <methods>; }
-keep class dev.avcrt.engine.rvc.RvcNative { native <methods>; }
-keep class dev.avcrt.engine.rvc.meanvc2.MeanVc2Pitch { native <methods>; }
