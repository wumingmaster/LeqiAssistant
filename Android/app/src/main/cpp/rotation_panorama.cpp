#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include "sweep_cameras.hpp"
#include "structural_lines.hpp"
#include <opencv2/stitching.hpp>
#include <opencv2/stitching/detail/warpers.hpp>
#include <opencv2/stitching/detail/blenders.hpp>
#include <algorithm>
#include <cmath>
#include <stdexcept>
#include <vector>

#ifdef __ANDROID__
#include <android/log.h>
#endif

namespace leqi {
using namespace cv;

// Find a full rectangle in the union of all projected inputs. A bounding box
// alone includes empty corners, especially with changes in head pitch.
static Rect cropCovered(const Mat& coverage) {
    Mat small;
    resize(coverage, small, Size(), .125, .125, INTER_AREA);
    std::vector<int> heights(small.cols + 1, 0);
    Rect best;
    for (int y = 0; y < small.rows; ++y) {
        std::vector<int> stack;
        for (int x = 0; x <= small.cols; ++x) {
            if (x < small.cols)
                heights[x] = small.at<uchar>(y,x) == 255 ? heights[x]+1 : 0;
            while (!stack.empty() && heights[stack.back()] > heights[x]) {
                int h = heights[stack.back()];
                stack.pop_back();
                int left = stack.empty() ? 0 : stack.back()+1;
                Rect candidate(left, y-h+1, x-left, h);
                if (candidate.area() > best.area()) best = candidate;
            }
            stack.push_back(x);
        }
    }
    // Use measured scale since resize rounds the small dimensions.
    double sx = double(coverage.cols)/small.cols, sy = double(coverage.rows)/small.rows;
    int x0 = cvCeil(best.x*sx)+2, y0 = cvCeil(best.y*sy)+2;
    return Rect(x0,y0,cvFloor(best.br().x*sx)-2-x0,cvFloor(best.br().y*sy)-2-y0);
}

// In the central field both coordinates follow a rectilinear projection.
// Outside it, taper the horizontal magnification to keep the ends of a wide
// sweep readable. Continue the vertical scale with a matching first derivative.
static Mat rectify(const Mat& sphere, const Mat& valid, Point origin,
                   double focal, double heading, double coreAngle,
                   const std::vector<Mat>& frames,const std::vector<detail::CameraParams>& cams) {
    const double limit=coreAngle*CV_PI/180;
    const double slope=1/(std::cos(limit)*std::cos(limit));
    auto horizontal=[&](double angle) {
        double z=std::abs(angle);
        return std::copysign(z<limit?std::tan(z):std::tan(limit)+(z-limit)*slope,angle);
    };
    double left=horizontal(origin.x/focal-heading)*focal;
    double right=horizontal((origin.x+sphere.cols)/focal-heading)*focal;
    if (!(right>left) || right-left>focal*10) throw std::runtime_error("unsupported sweep");
    // SphericalWarper's vertical coordinate is f*(pi/2 + elevation).
    double top=std::clamp(origin.y/focal-CV_PI/2,-1.22,1.22);
    double bottom=std::clamp((origin.y+sphere.rows)/focal-CV_PI/2,-1.22,1.22);
    const double outerGain=(1+.20*std::tan(limit))/std::cos(limit);
    double y0=std::min(0.,focal*std::tan(top)*outerGain), y1=std::max(0.,focal*std::tan(bottom)*outerGain);
    if (!(y1>y0)) throw std::runtime_error("invalid vertical field");
    double scale=std::min({1.,4800./(right-left),std::sqrt(8800000./((right-left)*(y1-y0)))});
    Size size(cvCeil((right-left)*scale),cvCeil((y1-y0)*scale));
    Mat mapX(size,CV_32F),mapY(size,CV_32F);
    for (int x=0;x<size.width;x++) {
        double u=(left+x/scale)/focal, q=std::abs(u);
        double angle=q<std::tan(limit)?std::atan(q):limit+(q-std::tan(limit))/slope;
        double gain=angle<=limit?1/std::cos(angle):
             (1+.20*std::tan(limit)*(-std::expm1(-(angle-limit)/.20)))/std::cos(limit);
        float srcX=float((heading+std::copysign(angle,u))*focal-origin.x);
        for (int y=0;y<size.height;y++) {
            mapX.at<float>(y,x)=srcX;
            mapY.at<float>(y,x)=float((CV_PI/2+std::atan((y0+y/scale)/(focal*gain)))*focal-origin.y);
        }
    }
    Mat mask, result;
    remap(valid,mask,mapX,mapY,INTER_LINEAR,BORDER_CONSTANT);
    Rect crop=cropCovered(mask);
    if (crop.width<64 || crop.height<64) throw std::runtime_error("not enough overlap");
    remap(sphere,result,mapX(crop),mapY(crop),INTER_LINEAR,BORDER_REPLICATE);
    std::vector<Matx33d> transforms;
    for (auto& cam:cams) {Mat rot;cam.R.convertTo(rot,CV_64F);Mat h=rot*cam.K().inv();transforms.emplace_back(h);}
    auto project=[&](size_t i,Point2f p)->Point2f {
        Vec3d v=transforms[i]*Vec3d(p.x,p.y,1.);
        double angle=atan2(v[0],v[2])-heading;
        if (std::abs(angle)>limit) return Point2f(NAN,NAN);
        double x=focal*std::tan(angle);
        double y=focal*v[1]/std::hypot(v[0],v[2])/std::cos(angle);
        return Point2f((x-left)*scale-crop.x,(y-y0)*scale-crop.y);
    };
    Mat field=structure::offsets(result,frames,project);
    // Adjust the existing inverse maps so unmodified texture is sampled only once.
    for(int y=0;y<crop.height;y++){
        float* srcY=mapY.ptr<float>(y+crop.y)+crop.x;
        const float* f0=field.ptr<float>(y/3);
        const float* f1=field.ptr<float>(y/3+1);
        double t=(y%3)/3.;
        for(int x=0;x<crop.width;x++){
            int j=x/3;double s=(x%3)/3.;
            double dy=(1-t)*((1-s)*f0[j]+s*f0[j+1])+t*((1-s)*f1[j]+s*f1[j+1]);
            if(std::abs(dy)<.02)continue;
            // Derivative of the spherical source row with respect to rectilinear output y.
            double u=(left+(crop.x+x)/scale)/focal;
            double theta=std::min(limit,std::atan(std::abs(u)));
            double gain=1/std::cos(theta);
            double v=(y0+(crop.y+y)/scale)/(focal*gain);
            srcY[x]+=dy/(scale*gain*(1+v*v));
        }
    }
    remap(sphere,result,mapX(crop),mapY(crop),INTER_LINEAR,BORDER_REPLICATE);
    return result;
}

Mat compose(const std::vector<Mat>& frames, int& used) {
    if (frames.size()<3) throw std::runtime_error("too few frames");
    auto stitcher=Stitcher::create(Stitcher::PANORAMA);
    auto cams=sweep::solve(frames);
    stitcher->setRegistrationResol(-1);
    auto status=stitcher->setTransform(frames,cams);
    if (status!=Stitcher::OK) throw std::runtime_error("camera initialization failed");
    std::vector<double> focals;
    for (const auto& c:cams) focals.push_back(c.focal);
    std::sort(focals.begin(),focals.end());
    const double work=stitcher->workScale();
    const double focal=.5*(focals[(cams.size()-1)/2]+focals[cams.size()/2])/work;
    if (!std::isfinite(focal)||focal<frames[0].cols*.2||focal>frames[0].rows*5)
        throw std::runtime_error("unreliable focal length");
    detail::SphericalWarper warper(focal);
    std::vector<Point> corners;
    std::vector<Size> sizes;
    std::vector<double> headings;
    for (size_t i=0;i<cams.size();i++) {
        const auto& cam=cams[i];
        Mat k;cam.K().convertTo(k,CV_32F);
        for (int axis=0;axis<2;axis++) {k.at<float>(axis,axis)/=work;k.at<float>(axis,2)/=work;}
        Size sz=frames[i].size();
        Rect r=warper.warpRoi(sz,k,cam.R);
        corners.push_back(r.tl());sizes.push_back(r.size());
        Point2f center=warper.warpPoint(Point2f(sz.width*.5f,sz.height*.5f),k,cam.R);
        headings.push_back(center.x/focal);
    }
    Rect roi=detail::resultRoi(corners,sizes);
#ifdef __ANDROID__
    __android_log_print(ANDROID_LOG_INFO,"LeqiSweep","focal %.1f sphere %dx%d at %d,%d, heading %.3f..%.3f", focal,roi.width,roi.height,roi.x,roi.y,headings.front(),headings.back());
#endif
    if (roi.width<=0 || roi.height<=0 || int64_t(roi.width)*roi.height>20000000)
        throw std::runtime_error("panorama dimensions exceed budget");
    // High-frequency texture comes from the graph-cut seam's selected exposure.
    // Restrict multi-band blending to a narrow spatial support near that seam.
    stitcher->setBlender(makePtr<detail::MultiBandBlender>(false,5));
    Mat panorama;
    status=stitcher->composePanorama(panorama);
    if (status!=Stitcher::OK || std::abs(roi.width-panorama.cols)>2 || std::abs(roi.height-panorama.rows)>2)
        throw std::runtime_error("inconsistent projected bounds");
    used=int(cams.size());
    return rectify(panorama,stitcher->resultMask().getMat(ACCESS_READ),roi.tl(),focal,
                   .5*(headings.front()+headings.back()),52.,frames,cams);
}
}
