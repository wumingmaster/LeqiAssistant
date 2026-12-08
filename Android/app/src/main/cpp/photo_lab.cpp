#include <algorithm>
#include <cmath>
#include <jni.h>
#include <opencv2/calib3d.hpp>
#include <opencv2/features2d.hpp>
#include <opencv2/imgproc.hpp>
#include <stdexcept>
#include <vector>

namespace {
using namespace cv;
using namespace std;
struct Matches {
  vector<Point2f> a, b;
  Mat homography;
};
struct Features {
  vector<KeyPoint> points;
  Mat descriptors;
};
float median(vector<float> values) {
  auto at = values.begin() + values.size() / 2;
  nth_element(values.begin(), at, values.end());
  return *at;
}
Features features(const Mat &rgb) {
  Mat gray;
  cvtColor(rgb, gray, COLOR_RGB2GRAY);
  Features out;
  ORB::create(2200)->detectAndCompute(gray, noArray(), out.points,
                                      out.descriptors);
  return out;
}
Matches match(const Features &a, const Features &b) {
  Matches result;
  if (!a.descriptors.empty() && b.descriptors.rows >= 2) {
    vector<vector<DMatch>> pairs;
    BFMatcher(NORM_HAMMING).knnMatch(a.descriptors, b.descriptors, pairs, 2);
    vector<Point2f> left, right;
    for (const auto &p : pairs)
      if (p.size() == 2 && p[0].distance < 0.77 * p[1].distance) {
        left.push_back(a.points[p[0].queryIdx].pt);
        right.push_back(b.points[p[0].trainIdx].pt);
      }
    if (left.size() >= 10) {
      Mat mask;
      result.homography = findHomography(left, right, RANSAC, 3, mask);
      for (int i = 0; !mask.empty() && i < mask.rows; i++)
        if (mask.at<uchar>(i)) {
          result.a.push_back(left[i]);
          result.b.push_back(right[i]);
        }
    }
  }
  if (result.a.size() < 10 || result.homography.empty())
    throw runtime_error("照片之间缺少可对齐的纹理，请检查顺序和重叠区域");
  return result;
}
Mat stack(const vector<Mat> &photos, bool trails) {
  const Size size = photos.front().size();
  auto reference = features(photos.front());
  Mat sum, weight(size, CV_32F, Scalar(1)), peak = photos.front().clone();
  photos.front().convertTo(sum, CV_32FC3);
  for (size_t i = 1; i < photos.size(); i++) {
    auto m = match(features(photos[i]), reference);
    vector<Point2f> corners = {{0, 0},
                               {float(size.width), 0},
                               {0, float(size.height)},
                               {float(size.width), float(size.height)}},
                    projected;
    perspectiveTransform(corners, projected, m.homography);
    for (int k = 0; k < 4; k++)
      if (norm(corners[k] - projected[k]) > size.width * .2)
        throw runtime_error("机位变动过大，请选择同一机位的照片");
    Mat frame, mask;
    warpPerspective(photos[i], frame, m.homography, size);
    warpPerspective(Mat(size, CV_8U, Scalar(255)), mask, m.homography, size,
                    INTER_NEAREST);
    if (trails)
      cv::max(peak, frame, peak);
    else {
      accumulate(frame, sum, mask);
      add(weight, Scalar(1), weight, mask);
    }
  }
  if (trails)
    return peak;
  vector<Mat> planes(3, weight);
  Mat weights, result;
  merge(planes, weights);
  divide(sum, weights, result);
  result.convertTo(result, CV_8UC3);
  return result;
}
struct Step {
  float yaw, dy;
};
Step measure(const Matches &m, float f, float cx, float cy) {
  vector<float> angles, heights;
  for (size_t k = 0; k < m.a.size(); k++) {
    float x1 = (m.a[k].x - cx) / f, x2 = (m.b[k].x - cx) / f;
    angles.push_back(atan(x1) - atan(x2));
    heights.push_back((m.a[k].y - cy) / sqrt(1 + x1 * x1) -
                      (m.b[k].y - cy) / sqrt(1 + x2 * x2));
  }
  return {median(angles), median(heights)};
}
Mat circle(const vector<Mat> &photos) {
  if (photos.size() != 13)
    throw runtime_error("水平一圈需要按顺序选择 13 张照片");
  const int w = photos[0].cols, h = photos[0].rows;
  float cx = (w - 1) * .5f, cy = (h - 1) * .5f;
  vector<Features> feats;
  for (auto &p : photos)
    feats.push_back(features(p));
  auto closure = match(feats.front(), feats.back());
  vector<Point2f> center = {{cx, cy}}, last;
  perspectiveTransform(center, last, closure.homography);
  if (abs(last[0].x - cx) > .15 * w || abs(last[0].y - cy) > .12 * h)
    throw runtime_error("首尾未闭合，请用最后一张对准第一张");
  vector<Matches> pairs;
  for (int i = 0; i < 12; i++)
    pairs.push_back(match(feats[i], feats[i + 1]));
  vector<Step> steps;
  float best = 1e9f, focal = 0, sum = 0;
  for (int j = 0; j <= 100; j++) {
    float f = w * (.34f + j * .025f), angle = 0;
    vector<Step> test;
    for (auto &pair : pairs) {
      auto s = measure(pair, f, cx, cy);
      angle += s.yaw;
      test.push_back(s);
    }
    float error = abs(abs(angle) - float(2 * CV_PI));
    if (error < best) {
      best = error;
      steps = test;
      focal = f;
      sum = angle;
    }
  }
  if (best > .15f)
    throw runtime_error("照片没有覆盖水平一圈");
  vector<float> yaw(13), height(13);
  for (int i = 0; i < 12; i++) {
    if (steps[i].yaw * sum <= 0 || abs(steps[i].yaw) > 1.25f)
      throw runtime_error("照片方向或顺序不一致");
    yaw[i + 1] = yaw[i] + steps[i].yaw * 2 * CV_PI / abs(sum);
    height[i + 1] = height[i] + steps[i].dy;
  }
  for (int i = 0; i < 12; i++)
    height[i] -= height.back() * i / 12;
  int ow = min(4800, int(round(2 * CV_PI * focal))), oh = h;
  Mat sumImg(oh, ow, CV_32FC3, Scalar::all(0)),
      weight(oh, ow, CV_32F, Scalar(0));
  for (int i = 0; i < 12; i++) {
    Mat mapX(oh, ow, CV_32F, Scalar(-1)), mapY(oh, ow, CV_32F, Scalar(-1)),
        alpha(oh, ow, CV_32F, Scalar(0));
    for (int x = 0; x < ow; x++) {
      float delta = remainder(x * (2 * CV_PI / ow) - CV_PI - yaw[i], 2 * CV_PI);
      if (abs(delta) >= atan(cx / focal))
        continue;
      float cosD = cos(delta), sx = cx + focal * tan(delta),
            a = min(1.f, min(sx, w - 1 - sx) / max(1.f, w * .18f));
      for (int y = 0; y < oh; y++) {
        float sy = cy + (y - cy - height[i]) / cosD;
        if (sy < 1 || sy > h - 2)
          continue;
        mapX.at<float>(y, x) = sx;
        mapY.at<float>(y, x) = sy;
        alpha.at<float>(y, x) = a;
      }
    }
    Mat warped;
    remap(photos[i], warped, mapX, mapY, INTER_LINEAR);
    warped.convertTo(warped, CV_32FC3);
    Mat a;
    merge(vector<Mat>(3, alpha), a);
    sumImg += warped.mul(a);
    weight += alpha;
  }
  int top = oh, bottom = -1;
  for (int y = 0; y < oh; y++)
    if (countNonZero(weight.row(y) > .001f) == ow) {
      top = min(top, y);
      bottom = y;
    }
  if (bottom - top < h * .35)
    throw runtime_error("上下漂移过大，无法生成连续全景");
  Mat weights;
  merge(vector<Mat>(3, weight), weights);
  divide(sumImg, weights, sumImg);
  Mat result;
  sumImg.rowRange(top, bottom + 1).convertTo(result, CV_8UC3);
  return result;
}
} // namespace

extern "C" JNIEXPORT void JNICALL
Java_party_xiaoyu_leqi_CameraLab_compose(JNIEnv *env, jclass, jlongArray input,
                                         jint mode, jlong output) {
  try {
    int n = env->GetArrayLength(input);
    if (n < 2 || n > 16)
      throw std::runtime_error("请选择 2–16 张照片");
    std::vector<jlong> ptr(n);
    env->GetLongArrayRegion(input, 0, n, ptr.data());
    std::vector<cv::Mat> photos;
    for (auto addr : ptr) {
      auto photo = *reinterpret_cast<cv::Mat *>(addr);
      if (!photos.empty() && photo.size() != photos[0].size())
        throw std::runtime_error("照片尺寸或方向不一致");
      photos.push_back(photo);
    }
    *reinterpret_cast<cv::Mat *>(output) =
        mode == 2 ? circle(photos) : stack(photos, mode == 1);
  } catch (const std::exception &e) {
    env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),
                  e.what());
  }
}
