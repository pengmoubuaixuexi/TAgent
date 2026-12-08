package cn.bugstack.ai.trigger.http.admin;

import cn.bugstack.ai.api.IAdminUserAdminService;
import cn.bugstack.ai.api.dto.AdminUserLoginRequestDTO;
import cn.bugstack.ai.api.dto.AdminUserQueryRequestDTO;
import cn.bugstack.ai.api.dto.AdminUserRequestDTO;
import cn.bugstack.ai.api.dto.AdminUserResponseDTO;
import cn.bugstack.ai.api.response.Response;
import cn.bugstack.ai.infrastructure.dao.IAdminUserDao;
import cn.bugstack.ai.infrastructure.dao.po.AdminUser;
import cn.bugstack.ai.trigger.project.ProjectSpaceService;
import cn.bugstack.ai.types.enums.ResponseCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.util.StringUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 管理员用户管理控制器
 *
 * @author bugstack虫洞栈
 * @description 管理员用户管理控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/admin/admin-user")
@CrossOrigin(origins = "*", allowedHeaders = "*", methods = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.DELETE, RequestMethod.OPTIONS})
public class AdminUserAdminController implements IAdminUserAdminService {

    @Resource
    private IAdminUserDao adminUserDao;

    @Resource
    private ProjectSpaceService projectSpaces;
    @Resource
    private TransactionTemplate transactions;

    @Resource
    private cn.bugstack.ai.trigger.security.AccountService accountService;
    @Resource
    private org.springframework.security.crypto.password.PasswordEncoder accountPasswordEncoder;

    /** 删除账号时一并删除该用户的聊天附件（原文与解析缓存）、文件类产物（代码运行生成的文件）和运行轨迹。 */
    @Resource
    private cn.bugstack.ai.infrastructure.adapter.repository.attachment.ChatFileService chatFileService;
    @Resource
    private cn.bugstack.ai.trigger.workspace.WorkspaceOutcomeService outcomeService;
    @Resource
    private cn.bugstack.ai.infrastructure.adapter.repository.trace.RunTraceStore runTraceStore;

    @Override
    @PostMapping("/create")
    public Response<Boolean> createAdminUser(@RequestBody AdminUserRequestDTO request) {
        try {
            log.info("创建用户 username={}", request.getUsername());
            
            // DTO转PO
            AdminUser adminUser = convertToAdminUser(request);
            adminUser.setCreateTime(LocalDateTime.now());
            adminUser.setUpdateTime(LocalDateTime.now());
            
            int result = adminUserDao.insert(adminUser);
            
            return Response.<Boolean>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(result > 0)
                    .build();
        } catch (Exception e) {
            log.error("创建管理员用户失败", e);
            return Response.<Boolean>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(false)
                    .build();
        }
    }

    @Override
    @PutMapping("/update-by-id")
    public Response<Boolean> updateAdminUserById(@RequestBody AdminUserRequestDTO request) {
        try {
            log.info("更新用户 id={}", request.getId());
            
            if (request.getId() == null) {
                return Response.<Boolean>builder()
                        .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                        .info("ID不能为空")
                        .data(false)
                        .build();
            }
            
            // DTO转PO
            AdminUser adminUser = convertToAdminUser(request);
            adminUser.setUpdateTime(LocalDateTime.now());
            
            int result = adminUserDao.updateById(adminUser);
            
            return Response.<Boolean>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(result > 0)
                    .build();
        } catch (Exception e) {
            log.error("根据ID更新管理员用户失败", e);
            return Response.<Boolean>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(false)
                    .build();
        }
    }

    @Override
    @PutMapping("/update-by-user-id")
    public Response<Boolean> updateAdminUserByUserId(@RequestBody AdminUserRequestDTO request) {
        try {
            log.info("更新用户 userId={}", request.getUserId());
            
            if (!StringUtils.hasText(request.getUserId())) {
                return Response.<Boolean>builder()
                        .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                        .info("用户ID不能为空")
                        .data(false)
                        .build();
            }
            
            // DTO转PO
            AdminUser adminUser = convertToAdminUser(request);
            adminUser.setUpdateTime(LocalDateTime.now());
            
            int result = adminUserDao.updateByUserId(adminUser);
            
            return Response.<Boolean>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(result > 0)
                    .build();
        } catch (Exception e) {
            log.error("根据用户ID更新管理员用户失败", e);
            return Response.<Boolean>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(false)
                    .build();
        }
    }

    @Override
    @DeleteMapping("/delete-by-id/{id}")
    public Response<Boolean> deleteAdminUserById(@PathVariable("id") Long id) {
        try {
            log.info("根据ID删除管理员用户请求：{}", id);
            
            AdminUser account = adminUserDao.queryById(id);
            int result = deleteAccount(account, () -> adminUserDao.deleteById(id));
            
            return Response.<Boolean>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(result > 0)
                    .build();
        } catch (Exception e) {
            log.error("根据ID删除管理员用户失败", e);
            return Response.<Boolean>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(false)
                    .build();
        }
    }

    @Override
    @DeleteMapping("/delete-by-user-id/{userId}")
    public Response<Boolean> deleteAdminUserByUserId(@PathVariable("userId") String userId) {
        try {
            log.info("根据用户ID删除管理员用户请求：{}", userId);
            
            AdminUser account = adminUserDao.queryByUserId(userId);
            int result = deleteAccount(account, () -> adminUserDao.deleteByUserId(userId));
            
            return Response.<Boolean>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(result > 0)
                    .build();
        } catch (Exception e) {
            log.error("根据用户ID删除管理员用户失败", e);
            return Response.<Boolean>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(false)
                    .build();
        }
    }

    private int deleteAccount(AdminUser account, java.util.function.IntSupplier delete) {
        if (account == null) return 0;
        int changed = transactions.execute(status -> {
            int rows = delete.getAsInt();
            if (rows > 0) projectSpaces.deleteUserProjects(account.getUserId());
            return rows;
        });
        if (changed > 0) deleteUserFiles(account.getUserId());
        return changed;
    }

    private void deleteUserFiles(String userId) {
        try {
            int files = chatFileService.deleteByUser(userId);
            int artifacts = outcomeService.deleteFilesOf(userId);
            int traces = runTraceStore.deleteUser(userId);
            log.info("删除账号附件 userId={} files={} fileArtifacts={} traces={}", userId, files, artifacts, traces);
        } catch (RuntimeException e) {
            log.warn("删除账号附件失败 userId={}: {}", userId, e.toString());
        }
    }

    @Override
    @GetMapping("/query-by-id/{id}")
    public Response<AdminUserResponseDTO> queryAdminUserById(@PathVariable("id") Long id) {
        try {
            log.info("根据ID查询管理员用户请求：{}", id);
            
            AdminUser adminUser = adminUserDao.queryById(id);
            if (adminUser == null) {
                return Response.<AdminUserResponseDTO>builder()
                        .code(ResponseCode.SUCCESS.getCode())
                        .info(ResponseCode.SUCCESS.getInfo())
                        .data(null)
                        .build();
            }
            
            AdminUserResponseDTO responseDTO = convertToAdminUserResponseDTO(adminUser);
            
            return Response.<AdminUserResponseDTO>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(responseDTO)
                    .build();
        } catch (Exception e) {
            log.error("根据ID查询管理员用户失败", e);
            return Response.<AdminUserResponseDTO>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(null)
                    .build();
        }
    }

    @Override
    @GetMapping("/query-by-user-id/{userId}")
    public Response<AdminUserResponseDTO> queryAdminUserByUserId(@PathVariable("userId") String userId) {
        try {
            log.info("根据用户ID查询管理员用户请求：{}", userId);
            
            AdminUser adminUser = adminUserDao.queryByUserId(userId);
            if (adminUser == null) {
                return Response.<AdminUserResponseDTO>builder()
                        .code(ResponseCode.SUCCESS.getCode())
                        .info(ResponseCode.SUCCESS.getInfo())
                        .data(null)
                        .build();
            }
            
            AdminUserResponseDTO responseDTO = convertToAdminUserResponseDTO(adminUser);
            
            return Response.<AdminUserResponseDTO>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(responseDTO)
                    .build();
        } catch (Exception e) {
            log.error("根据用户ID查询管理员用户失败", e);
            return Response.<AdminUserResponseDTO>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(null)
                    .build();
        }
    }

    @Override
    @GetMapping("/query-by-username/{username}")
    public Response<AdminUserResponseDTO> queryAdminUserByUsername(@PathVariable("username") String username) {
        try {
            log.info("根据用户名查询管理员用户请求：{}", username);
            
            AdminUser adminUser = adminUserDao.queryByUsername(username);
            if (adminUser == null) {
                return Response.<AdminUserResponseDTO>builder()
                        .code(ResponseCode.SUCCESS.getCode())
                        .info(ResponseCode.SUCCESS.getInfo())
                        .data(null)
                        .build();
            }
            
            AdminUserResponseDTO responseDTO = convertToAdminUserResponseDTO(adminUser);
            
            return Response.<AdminUserResponseDTO>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(responseDTO)
                    .build();
        } catch (Exception e) {
            log.error("根据用户名查询管理员用户失败", e);
            return Response.<AdminUserResponseDTO>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(null)
                    .build();
        }
    }

    @Override
    @GetMapping("/query-enabled")
    public Response<List<AdminUserResponseDTO>> queryEnabledAdminUsers() {
        try {
            log.info("查询启用状态的管理员用户列表");
            
            List<AdminUser> adminUsers = adminUserDao.queryEnabledUsers();
            List<AdminUserResponseDTO> responseDTOs = adminUsers.stream()
                    .map(this::convertToAdminUserResponseDTO)
                    .collect(Collectors.toList());
            
            return Response.<List<AdminUserResponseDTO>>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(responseDTOs)
                    .build();
        } catch (Exception e) {
            log.error("查询启用状态的管理员用户列表失败", e);
            return Response.<List<AdminUserResponseDTO>>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(null)
                    .build();
        }
    }

    @Override
    @GetMapping("/query-by-status/{status}")
    public Response<List<AdminUserResponseDTO>> queryAdminUsersByStatus(@PathVariable("status") Integer status) {
        try {
            log.info("根据状态查询管理员用户列表请求：{}", status);
            
            List<AdminUser> adminUsers = adminUserDao.queryByStatus(status);
            List<AdminUserResponseDTO> responseDTOs = adminUsers.stream()
                    .map(this::convertToAdminUserResponseDTO)
                    .collect(Collectors.toList());
            
            return Response.<List<AdminUserResponseDTO>>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(responseDTOs)
                    .build();
        } catch (Exception e) {
            log.error("根据状态查询管理员用户列表失败", e);
            return Response.<List<AdminUserResponseDTO>>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(null)
                    .build();
        }
    }

    @Override
    @PostMapping("/query-list")
    public Response<List<AdminUserResponseDTO>> queryAdminUserList(@RequestBody AdminUserQueryRequestDTO request) {
        try {
            log.info("根据条件查询管理员用户列表请求：{}", request);
            
            // 参数归一化 + 边界校验（避免 subList 越界、超大 pageSize 拖库）
            int pageNum = request.getPageNum() != null && request.getPageNum() > 0 ? request.getPageNum() : 1;
            int pageSize = request.getPageSize() != null ? request.getPageSize() : 10;
            if (pageSize < 1) pageSize = 10;
            if (pageSize > 100) pageSize = 100;
            int offset = (pageNum - 1) * pageSize;

            String userIdCond = StringUtils.hasText(request.getUserId()) ? request.getUserId() : null;
            String usernameCond = StringUtils.hasText(request.getUsername()) ? request.getUsername() : null;
            Integer statusCond = request.getStatus();

            // 条件与分页下推到 DB（LIMIT/OFFSET），不再 queryAll 全量拉进 JVM 内存过滤/subList 分页
            List<AdminUser> pagedUsers = adminUserDao.queryPageByCondition(userIdCond, usernameCond, statusCond, offset, pageSize);
            long total = adminUserDao.countByCondition(userIdCond, usernameCond, statusCond);
            log.info("查询管理员用户列表 total={} pageNum={} pageSize={} returned={}", total, pageNum, pageSize, pagedUsers.size());

            List<AdminUserResponseDTO> responseDTOs = pagedUsers.stream()
                    .map(this::convertToAdminUserResponseDTO)
                    .collect(Collectors.toList());
            
            return Response.<List<AdminUserResponseDTO>>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(responseDTOs)
                    .build();
        } catch (Exception e) {
            log.error("根据条件查询管理员用户列表失败", e);
            return Response.<List<AdminUserResponseDTO>>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(null)
                    .build();
        }
    }

    @Override
    @GetMapping("/query-all")
    public Response<List<AdminUserResponseDTO>> queryAllAdminUsers() {
        try {
            log.info("查询所有管理员用户");
            
            List<AdminUser> adminUsers = adminUserDao.queryAll();
            List<AdminUserResponseDTO> responseDTOs = adminUsers.stream()
                    .map(this::convertToAdminUserResponseDTO)
                    .collect(Collectors.toList());
            
            return Response.<List<AdminUserResponseDTO>>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(responseDTOs)
                    .build();
        } catch (Exception e) {
            log.error("查询所有管理员用户失败", e);
            return Response.<List<AdminUserResponseDTO>>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(null)
                    .build();
        }
    }

    @Override
    @PostMapping("/login")
    public Response<AdminUserResponseDTO> loginAdminUser(@RequestBody AdminUserLoginRequestDTO request) {
        try {
            log.info("管理员用户登录请求：{}", request.getUsername());
            
            AdminUser adminUser = accountService.authenticate(request.getUsername(), request.getPassword());
            if (adminUser == null) {
                return Response.<AdminUserResponseDTO>builder()
                        .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                        .info("用户名或密码错误")
                        .data(null)
                        .build();
            }
            
            // 检查用户状态
            if (adminUser.getStatus() == 0) {
                return Response.<AdminUserResponseDTO>builder()
                        .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                        .info("用户已被禁用")
                        .data(null)
                        .build();
            }
            
            if (adminUser.getStatus() == 2) {
                return Response.<AdminUserResponseDTO>builder()
                        .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                        .info("用户已被锁定")
                        .data(null)
                        .build();
            }
            
            AdminUserResponseDTO responseDTO = convertToAdminUserResponseDTO(adminUser);
            
            return Response.<AdminUserResponseDTO>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(responseDTO)
                    .build();
        } catch (Exception e) {
            log.error("管理员用户登录失败", e);
            return Response.<AdminUserResponseDTO>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(null)
                    .build();
        }
    }

    @Override
    @PostMapping("/validate-login")
    public Response<Boolean> validateAdminUserLogin(@RequestBody AdminUserLoginRequestDTO request) {
        try {
            log.info("管理员用户登录校验请求：{}", request.getUsername());
            
            // 参数校验
            if (!StringUtils.hasText(request.getUsername()) || !StringUtils.hasText(request.getPassword())) {
                return Response.<Boolean>builder()
                        .code(ResponseCode.ILLEGAL_PARAMETER.getCode())
                        .info("用户名或密码不能为空")
                        .data(false)
                        .build();
            }
            
            // 查询用户
            AdminUser adminUser = accountService.authenticate(request.getUsername(), request.getPassword());
            if (adminUser == null) {
                return Response.<Boolean>builder()
                        .code(ResponseCode.LOGIN_FAILED.getCode())
                        .info(ResponseCode.LOGIN_FAILED.getInfo())
                        .data(false)
                        .build();
            }
            
            // 检查用户状态
            if (adminUser.getStatus() == 0) {
                return Response.<Boolean>builder()
                        .code(ResponseCode.LOGIN_FAILED.getCode())
                        .info("用户已被禁用")
                        .data(false)
                        .build();
            }
            
            if (adminUser.getStatus() == 2) {
                return Response.<Boolean>builder()
                        .code(ResponseCode.LOGIN_FAILED.getCode())
                        .info("用户已被锁定")
                        .data(false)
                        .build();
            }
            
            // 登录校验成功
            return Response.<Boolean>builder()
                    .code(ResponseCode.SUCCESS.getCode())
                    .info(ResponseCode.SUCCESS.getInfo())
                    .data(true)
                    .build();
        } catch (Exception e) {
            log.error("管理员用户登录校验失败", e);
            return Response.<Boolean>builder()
                    .code(ResponseCode.UN_ERROR.getCode())
                    .info(ResponseCode.UN_ERROR.getInfo())
                    .data(false)
                    .build();
        }
    }

    /**
     * DTO转PO
     */
    private AdminUser convertToAdminUser(AdminUserRequestDTO requestDTO) {
        AdminUser adminUser = new AdminUser();
        BeanUtils.copyProperties(requestDTO, adminUser);
        adminUser.setRole("USER");
        if (StringUtils.hasText(requestDTO.getPassword())) {
            adminUser.setPassword(accountPasswordEncoder.encode(requestDTO.getPassword()));
        } else {
            AdminUser existing = requestDTO.getId() != null ? adminUserDao.queryById(requestDTO.getId())
                    : adminUserDao.queryByUserId(requestDTO.getUserId());
            if (existing == null) throw new IllegalArgumentException("密码不能为空");
            adminUser.setPassword(existing.getPassword());
        }
        return adminUser;
    }

    /**
     * PO转DTO
     */
    private AdminUserResponseDTO convertToAdminUserResponseDTO(AdminUser adminUser) {
        AdminUserResponseDTO responseDTO = new AdminUserResponseDTO();
        BeanUtils.copyProperties(adminUser, responseDTO);
        return responseDTO;
    }

}
