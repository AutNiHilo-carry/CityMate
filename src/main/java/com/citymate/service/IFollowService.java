package com.citymate.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.citymate.dto.Result;
import com.citymate.entity.Follow;

/**
 * 服务类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IFollowService extends IService<Follow> {

  Result follow(Long followUserId, Boolean isFollow);

  Result isFollow(Long followUserId);

  Result followCommons(Long id);
}
