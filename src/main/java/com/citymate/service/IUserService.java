package com.citymate.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.citymate.dto.LoginFormDTO;
import com.citymate.dto.Result;
import com.citymate.entity.User;
import javax.servlet.http.HttpSession;

/**
 * 服务类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IUserService extends IService<User> {

  Result sendCode(String phone, HttpSession session);

  Result login(LoginFormDTO loginForm, HttpSession session);

  Result signInToday();

  Result queryCurrentMonthConsecutiveSignInDays();

  Result logout(String token);

  Result queryUserById(Long userId);
}
