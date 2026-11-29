package com.citymate.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.citymate.dto.Result;
import com.citymate.entity.ShopType;
import com.citymate.mapper.ShopTypeMapper;
import com.citymate.service.IShopTypeService;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class ShopTypeServiceImpl extends ServiceImpl<ShopTypeMapper, ShopType>
    implements IShopTypeService {

  @Override
  public Result queryTypeList() {
    List<ShopType> typeList = query().orderByAsc("sort").list();
    return Result.ok(typeList);
  }
}
