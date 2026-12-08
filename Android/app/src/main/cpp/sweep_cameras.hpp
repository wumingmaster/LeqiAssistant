#pragma once
#include <opencv2/calib3d.hpp>
#include <opencv2/features2d.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/stitching/detail/motion_estimators.hpp>
#include <algorithm>
#include <cmath>
#include <stdexcept>
#include <vector>

namespace leqi {
namespace sweep {
using namespace cv;

struct Features { std::vector<KeyPoint> keys; Mat descriptors; };
struct Link {
    int a,b;
    std::vector<Point2f> fromB,toA;
};
struct Fit { Matx33d rotation; double error; };

// Balanced support across the frame keeps a textured shelf from dominating
// the motion estimated for the more distant wall.
static Link match(int a,int b,const Features& fa,const Features& fb, Size sz) {
    Link edge{a,b,{},{}};
    if (fa.descriptors.rows<8 || fb.descriptors.rows<8) return edge;
    BFMatcher matcher(NORM_L2);
    std::vector<std::vector<DMatch>> pairs;
    matcher.knnMatch(fb.descriptors,fa.descriptors,pairs,2);
    std::vector<Point2f> src,dst;
    for (auto& p:pairs) if (p.size()==2 && p[0].distance<.74*p[1].distance) {
        src.push_back(fb.keys[p[0].queryIdx].pt);
        dst.push_back(fa.keys[p[0].trainIdx].pt);
    }
    if (src.size()<20) return edge;
    Mat inliers;
    Mat homography=findHomography(src,dst,RANSAC,2.4,inliers,1600,.995);
    if (homography.empty()) return edge;
    int bins[8][8]={};
    for (size_t k=0;k<src.size();k++) if (inliers.at<uchar>(int(k))) {
        auto p=src[k];
        int& n=bins[std::clamp(int(p.y*8/sz.height),0,7)][std::clamp(int(p.x*8/sz.width),0,7)];
        if (n++>=3) continue;
        edge.fromB.push_back(p);edge.toA.push_back(dst[k]);
    }
    return edge;
}

static Vec3d ray(Point2f pt,Point2d c,double f) {
    return normalize(Vec3d((pt.x-c.x)/f,(pt.y-c.y)/f,1));
}

static Matx33d rotationOf(const Matx33d& cross) {
    Mat w,u,vt;
    SVD::compute(Mat(cross),w,u,vt);
    if (determinant(u*vt)<0) u.col(2)*=-1;
    Mat q=u*vt;
    return Matx33d(q);
}

static Fit fit(const Link& link,Point2d c,double f) {
    Matx33d r=Matx33d::eye();
    std::vector<Vec3d> a,b;
    for (size_t k=0;k<link.fromB.size();k++) {
        a.push_back(ray(link.toA[k],c,f));b.push_back(ray(link.fromB[k],c,f));
    }
    double cost=0;
    for (int pass=0;pass<3;pass++) {
        Matx33d cross=Matx33d::zeros();
        for (size_t k=0;k<a.size();k++) {
            Vec3d pred=r*b[k];
            double error=norm(pred-a[k])*f;
            double wt=pass==0?1:std::min(1.,1.5/std::max(.05,error));
            cross+=wt*(a[k]*b[k].t());
        }
        r=rotationOf(cross);
    }
    for (size_t k=0;k<a.size();k++) {
        Vec3d v=r*b[k];
        Point2d p(c.x+f*v[0]/v[2],c.y+f*v[1]/v[2]);
        cost+=std::min(8.,norm(p-Point2d(link.toA[k])));
    }
    return {r,cost/a.size()};
}

static std::vector<detail::CameraParams> solve(const std::vector<Mat>& images) {
    int n=int(images.size());
    double scale=std::min(1.,800./std::max(images[0].cols,images[0].rows));
    Size sz(cvRound(images[0].cols*scale),cvRound(images[0].rows*scale));
    auto detector=SIFT::create(1350);
    std::vector<Features> features(n);
    for (int i=0;i<n;i++) {
        Mat gray;
        resize(images[i],gray,sz,0,0,INTER_AREA);
        cvtColor(gray,gray,COLOR_BGR2GRAY);
        detector->detectAndCompute(gray,noArray(),features[i].keys,features[i].descriptors);
    }
    std::vector<Link> edges;
    for (int a=0;a<n;a++) for (int b=a+1;b<std::min(n,a+5);b++) {
        Link e=match(a,b,features[a],features[b],sz);
        if (e.fromB.size()>=16) edges.push_back(std::move(e));
    }
    if (int(edges.size())<n-1) throw std::runtime_error("insufficient overlapping frames");
    Point2d center((sz.width-1)*.5,(sz.height-1)*.5);
    // With one lens the focal length is shared. Search it against all
    // overlapping image pairs, then refine between the neighboring samples.
    auto score=[&](double f) {
        double sum=0,weights=0;
        for (auto& e:edges) {
            double w=std::min(70.,double(e.toA.size()))*std::sqrt(e.b-e.a);
            sum+=w*fit(e,center,f).error;weights+=w;
        }
        return sum/weights;
    };
    double best=sz.width,bestScore=INFINITY;
    const double step=.07*sz.width;
    for (double f=.48*sz.width;f<=2.45*sz.width;f+=step) {
        double s=score(f);
        if (s<bestScore) {best=f;bestScore=s;}
    }
    double coarse=best;
    for (int k=-3;k<=3;k++) {
        double f=coarse+k*step/4,s=score(f);
        if (s<bestScore) {best=f;bestScore=s;}
    }
    struct RotationEdge { int a,b; Matx33d r; double weight; };
    std::vector<RotationEdge> rotations;
    for (auto& e:edges) {
        Fit t=fit(e,center,best);
        if (t.error>4.5) continue;
        rotations.push_back({e.a,e.b,t.rotation,std::min(80.,double(e.toA.size()))/(.5+t.error*t.error)});
    }
    // Initialize via strongest links, then average all loop constraints on
    // SO(3). A single adjacent homography never controls the rest of the sweep.
    int mid=n/2;
    std::vector<Matx33d> poses(n,Matx33d::eye());
    std::vector<bool> set(n,false);set[mid]=true;
    for (int i=1;i<n;i++) {
        const RotationEdge* chosen=nullptr;
        for (auto& e:rotations) if (set[e.a]!=set[e.b] && (!chosen||e.weight>chosen->weight)) chosen=&e;
        if (!chosen) throw std::runtime_error("disconnected rotation trajectory");
        auto& e=*chosen;
        if (set[e.a]) poses[e.b]=poses[e.a]*e.r;
        else poses[e.a]=poses[e.b]*e.r.t();
        set[e.a]=set[e.b]=true;
    }
    for (int iter=0;iter<60;iter++) {
        for (int i=0;i<n;i++) if (i!=mid) {
            Matx33d sum=Matx33d::zeros();
            for (auto& e:rotations) {
                if (i!=e.a && i!=e.b) continue;
                Matx33d implied=i==e.b?poses[e.a]*e.r:poses[e.b]*e.r.t();
                double dist=norm(poses[i]-implied);
                sum+=e.weight*std::min(1.,.025/std::max(1e-7,dist))*implied;
            }
            poses[i]=rotationOf(sum);
        }
    }
    std::vector<Mat> level(n);
    for (int i=0;i<n;i++) Mat(poses[i]).convertTo(level[i],CV_32F);
    detail::waveCorrect(level,detail::WAVE_CORRECT_HORIZ);
    double midHeading=std::atan2(level[mid].at<float>(0,2),level[mid].at<float>(2,2));
    Mat centerYaw=(Mat_<float>(3,3)<<cos(midHeading),0,-sin(midHeading),0,1,0,sin(midHeading),0,cos(midHeading));
    std::vector<detail::CameraParams> cams(n);
    for (int i=0;i<n;i++) {
        cams[i].focal=best/scale;
        cams[i].ppx=(images[i].cols-1)*.5; cams[i].ppy=(images[i].rows-1)*.5;
        cams[i].R=centerYaw*level[i];
    }
    return cams;
}
}
}
