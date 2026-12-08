#include <jni.h>
#include <opencv2/core.hpp>
#include <vector>

namespace leqi { cv::Mat compose(const std::vector<cv::Mat>&,int&); }

extern "C" JNIEXPORT jint JNICALL
Java_party_xiaoyu_leqi_RotationPanorama_compose(JNIEnv* env,jclass,jlongArray addresses,jlong output) {
    try {
        jsize n=env->GetArrayLength(addresses);
        std::vector<jlong> ptrs(n);
        env->GetLongArrayRegion(addresses,0,n,ptrs.data());
        if (env->ExceptionCheck()) return 0;
        std::vector<cv::Mat> frames;
        for (jlong ptr:ptrs) frames.push_back(*reinterpret_cast<cv::Mat*>(ptr));
        cv::setRNGSeed(42);
        int used=0;
        *reinterpret_cast<cv::Mat*>(output)=leqi::compose(frames,used);
        return used;
    } catch (const std::exception& e) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),e.what());
        return 0;
    }
}
