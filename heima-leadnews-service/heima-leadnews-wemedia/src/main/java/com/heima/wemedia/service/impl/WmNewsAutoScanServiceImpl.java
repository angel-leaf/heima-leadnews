package com.heima.wemedia.service.impl;

import com.alibaba.fastjson.JSON;
import com.alibaba.nacos.common.utils.StringUtils;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.heima.apis.article.IArticleClient;
import com.heima.file.service.FileStorageService;
import com.heima.model.article.dtos.ArticleDto;
import com.heima.model.common.dtos.ResponseResult;
import com.heima.model.common.enums.AppHttpCodeEnum;
import com.heima.model.wemedia.pojos.WmChannel;
import com.heima.model.wemedia.pojos.WmNews;
import com.heima.model.wemedia.pojos.WmSensitive;
import com.heima.model.wemedia.pojos.WmUser;
import com.heima.utils.common.SensitiveWordUtil;
import com.heima.wemedia.mapper.WmChannelMapper;
import com.heima.wemedia.mapper.WmNewsMapper;
import com.heima.wemedia.mapper.WmSensitiveMapper;
import com.heima.wemedia.mapper.WmUserMapper;
import com.heima.wemedia.service.WmNewsAutoScanService;
import lombok.extern.slf4j.Slf4j;
import org.apache.hadoop.hbase.client.Table;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.xml.ws.Response;
import java.io.File;
import java.util.*;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.Collectors;


@Service
@Slf4j
@Transactional
public class WmNewsAutoScanServiceImpl implements WmNewsAutoScanService {

    @Autowired
    private WmNewsMapper wmNewsMapper;




    @Override
    @Async
    public void autoScanWmNews(Integer id) {
        //1查询自媒体文章
        WmNews wmNews = wmNewsMapper.selectById(id);
        //验证文章是否存在
        if (wmNews == null){
            throw new RuntimeException("文章不存在");
        }
        //文章是否是待审核状态
        if (wmNews.getStatus().equals(WmNews.Status.SUBMIT.getCode())){
            //从内容中提取纯文本和图片
            Map<String,Object> textAndImages = handleTextAndImages(wmNews);


            //自管理的敏感词过滤
            boolean isSensitive = handleSensitiveScan((String) textAndImages.get("content"), wmNews);
            if(!isSensitive) return;


            //2审核文本内容
            boolean isTextScan = handleTextScan((String) textAndImages.get("content") , wmNews);
            if (!isTextScan) return ;
            //3审核图片
            boolean isImageScan = handleImageScan((List<String>) textAndImages.get("images") , wmNews);
            //4审核成功，保存文章数据
            ResponseResult responseResult = saveAppArticle(wmNews);
            if (!responseResult.getCode().equals(AppHttpCodeEnum.SUCCESS.getCode())){
                throw new  RuntimeException ("保存文章失败");
            }
            //保存article_id
            wmNews.setArticleId((Long) responseResult.getData());
            wmNews.setStatus(WmNews.Status.PUBLISHED.getCode());
            wmNews.setReason("审核成功");
            wmNewsMapper.updateById(wmNews);


        }









    }
    @Autowired
    private WmSensitiveMapper wmSensitiveMapper;

    /**
     * 自管理的敏感词审核
     * @param content
     * @param wmNews
     * @return
     */
    private boolean handleSensitiveScan(String content, WmNews wmNews) {

        boolean flag = true;

        //获取所有的敏感词
        List<WmSensitive> wmSensitives = wmSensitiveMapper.selectList(Wrappers.<WmSensitive>lambdaQuery().select(WmSensitive::getSensitives));
        List<String> sensitiveList = wmSensitives.stream().map(WmSensitive::getSensitives).collect(Collectors.toList());

        //初始化敏感词库
        SensitiveWordUtil.initMap(sensitiveList);

        //查看文章中是否包含敏感词
        Map<String, Integer> map = SensitiveWordUtil.matchWords(content);
        if(map.size() >0){
            updateWmNews(wmNews,(short) 2,"当前文章中存在违规内容"+map);
            flag = false;
        }

        return flag;
    }

    /**
     * 修改文章内容
     * @param wmNews
     * @param status
     * @param reason
     */
    private void updateWmNews(WmNews wmNews, short status, String reason) {
        wmNews.setStatus(status);
        wmNews.setReason(reason);
        wmNewsMapper.updateById(wmNews);
    }

    @Autowired
    private WmChannelMapper wmChannelMapper;
    @Autowired
    private WmUserMapper wmUserMapper;
    @Autowired
    private IArticleClient iArticleClient;
    private ResponseResult saveAppArticle(WmNews wmNews) {
        ArticleDto dto = new ArticleDto();
        //属性的拷贝
        BeanUtils.copyProperties(wmNews,dto);
        //文章的布局
        dto.setLayout(wmNews.getType());
        //频道
        WmChannel wmChannel = wmChannelMapper.selectById(wmNews.getChannelId());
        if (wmChannel != null){
            dto.setChannelName(wmChannel.getName());
        }
        //作者
        dto.setAuthorId(wmNews.getUserId().longValue());
        WmUser wmUser = wmUserMapper.selectById(wmNews.getUserId());
        if (wmUser != null){
            dto.setAuthorName(wmUser.getName());
        }
        //设置文章id
        if (wmNews.getArticleId() != null){
            dto.setId(wmNews.getId().longValue());
        }
        dto.setCreatedTime(wmNews.getCreatedTime());
        return   iArticleClient.saveArticle(dto);


    }


    @Autowired
    private FileStorageService fileStorageService;
    private boolean handleImageScan(List<String> images, WmNews wmNews) {
        boolean flag  = true;
        if (images != null && images.size() > 0) {
            return flag ;
        }

        //从minio下载图片
        //图片去重
        images = images.stream().distinct().collect(Collectors.toList());
        List<byte[]> imageList = new ArrayList<>();
        for (String imageUrl : images){
            byte[] bytes = fileStorageService.downLoadFile(imageUrl);
            imageList.add(bytes);
        }
        //跳过审核，直接成功
        return flag;

    }

    private boolean handleTextScan(String content, WmNews wmNews) {
        boolean flag =  true ;
        //如果标题和内容都为空，那么直接通过
        // 检查标题和内容是否都为空
        if ((wmNews.getTitle() == null || wmNews.getTitle().trim().isEmpty()) &&
                (content == null || content.trim().isEmpty())) {
            return flag;
        }
        //跳过审核直接通过
        wmNews.setStatus(WmNews.Status.SUCCESS.getCode());
        return flag ;




    }

    private Map<String, Object> handleTextAndImages(WmNews wmNews) {
        //文本
        StringBuilder content = new StringBuilder();
        //图片
        List<String> images = new ArrayList<>();
        //1从自媒体文章中提取文本和图片
        if(StringUtils.isNotBlank(wmNews.getContent())){
            List<Map> maps = JSON.parseArray(wmNews.getContent(), Map.class);
            for (Map map : maps){
                if(map.get("type").equals("text")){
                    content.append(map.get("value"));
                }else if(map.get("type").equals("image")){
                    images.add((String) map.get("value"));
                }
            }


        }
        //2提取文章的封面图片
        if(StringUtils.isNotBlank(wmNews.getImages())){
            String[] spilts = wmNews.getImages().split(",");
            images.addAll(Arrays.asList(spilts));
        }

        Map<String,Object> resultMap = new HashMap<>();
        resultMap.put("content",content.toString());
        resultMap.put("images",images);
        return resultMap;




    }


}
