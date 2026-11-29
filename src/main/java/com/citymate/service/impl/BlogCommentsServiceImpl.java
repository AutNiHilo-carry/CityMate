package com.citymate.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.citymate.entity.BlogComments;
import com.citymate.mapper.BlogCommentsMapper;
import com.citymate.service.IBlogCommentsService;
import org.springframework.stereotype.Service;

/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class BlogCommentsServiceImpl extends ServiceImpl<BlogCommentsMapper, BlogComments>
    implements IBlogCommentsService {}
