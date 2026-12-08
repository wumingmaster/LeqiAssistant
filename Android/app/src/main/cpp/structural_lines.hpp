#pragma once
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <cmath>
#include <vector>

namespace leqi::structure {
using namespace cv;
struct Contour { std::vector<Point2f> points; float slope, intercept, strength; int polarity; };

// Only edges independently seen as a long straight segment in a source frame
// can constrain the output. Do not straighten silhouettes, corners or branches.
template<class Project>
Mat offsets(const Mat& preview,const std::vector<Mat>& images,Project project) {
    Mat gray; cvtColor(preview,gray,COLOR_BGR2GRAY);
    Mat gradient; Sobel(gray,gradient,CV_32F,0,1,3,.125);
    auto detector=createLineSegmentDetector(LSD_REFINE_STD);
    std::vector<Contour> paths;
    const int radius=std::clamp(cvRound(preview.rows*.013),6,22);
    for (size_t i=0;i<images.size();i++) {
        Mat input;
        resize(images[i],input,Size(),.5,.5,INTER_AREA);cvtColor(input,input,COLOR_BGR2GRAY);
        std::vector<Vec4f> lines;detector->detect(input,lines);
        for(auto& seg:lines) {
            Point2f a(seg[0]*2,seg[1]*2),b(seg[2]*2,seg[3]*2);
            if (norm(a-b)<images[i].cols*.32) continue;
            Point2f first=a*.5f,last=b*.5f;
            a=project(i,a);b=project(i,b);
            if (!std::isfinite(a.x)||!std::isfinite(b.x)) continue;
            if(a.x>b.x){std::swap(a,b);std::swap(first,last);}
            float length=b.x-a.x;
            if(length<preview.cols*.075 || std::abs(b.y-a.y)>.36*length)continue;
            float k=(b.y-a.y)/length, intercept=a.y-k*a.x;
            Point2f normDown(last.y-first.y,first.x-last.x);
            normDown*=float(-1/norm(normDown));
            float upper[9],lower[9];
            auto intensity=[&](Point2f q){return input.at<uchar>(std::clamp(cvRound(q.y),0,input.rows-1),std::clamp(cvRound(q.x),0,input.cols-1));};
            for(int s=0;s<9;s++){
                Point2f q=first+(last-first)*((s+1)*.1f);
                upper[s]=intensity(q-normDown*2.f);lower[s]=intensity(q+normDown*2.f);
            }
            std::nth_element(upper,upper+4,upper+9);std::nth_element(lower,lower+4,lower+9);
            for (int sign:{-1,1}) {
                if(sign*(lower[4]-upper[4])<5)continue;
                std::vector<Point2f> pts;
                double strength=0;
                // Extend a detected segment only along a same-polarity contour
                // within a narrow corridor of the original line.
                int left=std::max(2,cvRound(a.x-length*.50)),right=std::min(preview.cols-3,cvRound(b.x+length*.50));
                std::vector<Point2f> best;
                double bestStrength=0;
                for(int x=left;x<=right;x+=3) {
                    int predicted=cvRound(k*x+intercept);
                    float score=0;int peak=0;
                    for(int y=std::max(2,predicted-radius);y<=std::min(preview.rows-3,predicted+radius);y++){
                        const float* row=gradient.ptr<float>(y);
                        float value=sign*(row[x-1]+2*row[x]+row[x+1])*.25f;
                        float penalized=value-.35f*std::abs(y-predicted);
                        int above=gray.at<uchar>(std::max(0,y-4),x),below=gray.at<uchar>(std::min(gray.rows-1,y+4),x);
                        float colorError=std::max(0.f,float(std::abs(above-upper[4])-14))+std::max(0.f,float(std::abs(below-lower[4])-14));
                        penalized-=.9f*colorError;
                        if(penalized>score){score=penalized;peak=y;}
                    }
                    if(score>=5 && (pts.empty() || std::abs(peak-pts.back().y)<radius*.9)){
                        // Fit a parabola to the signed gradient peak so the displacement
                        // field follows the edge between rows on shallow diagonals.
                        float offset = 0;
                        if (peak > 0 && peak + 1 < gradient.rows) {
                            auto response = [&](int y) {
                                const float* row = gradient.ptr<float>(y);
                                return sign * (row[x-1] + 2*row[x] + row[x+1]) * .25f;
                            };
                            float above = response(peak-1), center = response(peak), below = response(peak+1);
                            float curvature = above - 2*center + below;
                            if (center >= above && center >= below && curvature < -.01f)
                                offset = .5f * (above - below) / curvature;
                        }
                        pts.emplace_back(x, peak + offset);
                        strength += score;
                    }else{
                        if(pts.size()>best.size()){best=pts;bestStrength=strength;}
                        pts.clear();strength=0;
                    }
                }
                if(pts.size()>best.size()){best.swap(pts);bestStrength=strength;}
                if(best.size()<20 || best.back().x-best.front().x<length*.65 || bestStrength/best.size()<10)continue;
                Vec4f line;fitLine(best,line,DIST_L2,0,.01,.01);
                float fitted=line[1]/line[0];
                paths.push_back({std::move(best),fitted,line[3]-fitted*line[2],float(bestStrength),sign});
            }
        }
    }
    // Longer, well-supported segments own their neighborhood. Several weaker
    // detections of the same edge must not bend it back in another direction.
    std::sort(paths.begin(),paths.end(),[](const auto& a,const auto& b){
        return a.points.size()>b.points.size();
    });
    const int step=3;
    Size grid((preview.cols+step-1)/step+1,(preview.rows+step-1)/step+1);
    Mat field=Mat::zeros(grid,CV_32F), weights=Mat::zeros(grid,CV_32F);
    // Unite observations of the same physical edge before fitting its target.
    // Otherwise each image can straighten a short run to a different slope.
    std::vector<Contour> joined;
    for(auto& p:paths){
        Contour* match=nullptr;
        for(auto& q:joined){
            float left=std::max(p.points.front().x,q.points.front().x);
            float right=std::min(p.points.back().x,q.points.back().x);
            if(p.polarity!=q.polarity || right-left<42 || std::abs(p.slope-q.slope)>.17f)continue;
            int agree=0;
            for(int j=1;j<=7;j++){
                float x=left+(right-left)*j/8;
                auto near=[&](const auto& pts){
                    auto it=std::lower_bound(pts.begin(),pts.end(),x,[](const auto& u,float v){return u.x<v;});
                    return it->y;
                };
                if(std::abs(near(p.points)-near(q.points))<=3)agree++;
            }
            if(agree>=6){match=&q;break;}
        }
        if(!match){joined.emplace_back(std::move(p));continue;}
        float lo=match->points.front().x,hi=match->points.back().x;
        std::vector<Point2f> complete;
        for(auto pt:p.points)if(pt.x<lo-1.5f)complete.push_back(pt);
        complete.insert(complete.end(),match->points.begin(),match->points.end());
        for(auto pt:p.points)if(pt.x>hi+1.5f)complete.push_back(pt);
        match->points.swap(complete);
    }
    for(auto& path:joined){
        auto& pts=path.points;
        // Remove the turn onto the next wall at a real corner. Fit the chord
        // through robust end estimates so the adjoining walls stay connected.
        auto trim=[&](bool trailing){
            for(int count=0;count<12 && pts.size()>26;count++){
                auto a=trailing?pts.back():pts.front();
                auto b=trailing?pts[pts.size()-6]:pts[5];
                if(std::abs((a.y-b.y)/(a.x-b.x)-path.slope)<.27f)break;
                if(trailing)pts.pop_back();else pts.erase(pts.begin());
            }
        };
        trim(false);trim(true);
        Point2f a{},b{};
        for(int j=0;j<6;j++){a+=pts[j];b+=pts[pts.size()-1-j];}a*=1.f/6;b*=1.f/6;
        path.slope=(b.y-a.y)/(b.x-a.x);path.intercept=a.y-path.slope*a.x;
        float importance=std::sqrt(float(pts.size()))*path.strength/std::max(1.f,float(pts.size()));
        for(size_t j=0;j<path.points.size();j++) {
            const Point2f p=path.points[j];
            float y=path.slope*p.x+path.intercept;
            int gx=cvRound(p.x/step);float gy=y/step;
            if(gx<0||gx>=grid.width||gy<0||gy>=grid.height)continue;
            // Median suppresses isolated one-pixel changes from JPEG and texture.
            float err[5];
            for(int t=-2;t<=2;t++){
                auto q=path.points[std::clamp(int(j)+t,0,int(path.points.size())-1)];
                err[t+2]=q.y-(path.slope*q.x+path.intercept);
            }
            std::nth_element(err,err+2,err+5);
            float amp=std::clamp(err[2],-float(radius),float(radius));
            float ends=std::min(1.f,float(std::min(j,path.points.size()-1-j))/8);
            const int spread=std::max(5,radius);
            for(int row=std::max(0,int(gy)-spread);row<=std::min(grid.height-1,int(gy)+spread);row++){
                float d=std::abs(row-gy)/spread;
                if(d>=1)continue;
                float w=ends*(1-d*d)*(1-d*d);
                float priority=w*w*importance;
                if(priority>weights.at<float>(row,gx)){
                    weights.at<float>(row,gx)=priority;
                    field.at<float>(row,gx)=amp*w;
                }
            }
        }
    }
    GaussianBlur(field,field,Size(3,3),.60);
    return field;
}
}
