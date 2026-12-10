# The shared-memory bridge uses statically named JNI exports.
-keep class dev.liminspace.engine.rvc.live.LiveBridge { native <methods>; }
-keep class dev.liminspace.engine.rvc.RvcNative { native <methods>; }
-keep class dev.liminspace.engine.rvc.meanvc2.MeanVc2Pitch { native <methods>; }
