package com.equiphub.api.security;

import com.equiphub.api.repository.CourseRepository;
import com.equiphub.api.model.Course;
import com.equiphub.api.exception.ResourceNotFoundException;
import com.equiphub.api.model.Penalty;
import com.equiphub.api.model.Request;
import com.equiphub.api.model.User;
import com.equiphub.api.repository.PenaltyRepository;
import com.equiphub.api.repository.RequestRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Record-level access rules that role checks cannot express. Every method
 * throws {@link AccessDeniedException} (HTTP 403) when access is refused.
 */
@Component
@RequiredArgsConstructor
public class AccessGuard {

    private final RequestRepository requestRepository;
    private final PenaltyRepository penaltyRepository;
    private final CourseRepository courseRepository;

    /** System admins may use any department; everyone else only their own. */
    public void requireDepartment(CustomUserDetails user, UUID departmentId) {
        if (!inDepartment(user, departmentId)) {
            throw new AccessDeniedException("Access restricted to your own department");
        }
    }

    /**
     * Students may use their own requests. Staff may use requests in their
     * department, and any request that names them as an approver.
     */
    @Transactional(readOnly = true)
    public void requireRequest(CustomUserDetails user, String requestId) {
        Request request = requestRepository.findById(requestId)
                .orElseThrow(() -> new ResourceNotFoundException("Request", "id", requestId));

        boolean allowed = user.getRole() == User.Role.STUDENT
                ? is(user, request.getStudent())
                : inDepartment(user, request.getDepartment().getDepartmentId())
                        || is(user, request.getSupervisor())
                        || is(user, request.getInstructor())
                        || (request.getCourse() != null && is(user, request.getCourse().getLecturer()));
        if (!allowed) {
            throw new AccessDeniedException("No access to request " + requestId);
        }
    }

    /** Staff may manage penalties raised on requests in their department. */
    @Transactional(readOnly = true)
    public void requirePenalty(CustomUserDetails user, Integer penaltyId) {
        Penalty penalty = penaltyRepository.findById(penaltyId)
                .orElseThrow(() -> new ResourceNotFoundException("Penalty", "id", penaltyId));
        requireDepartment(user, penalty.getRequest().getDepartment().getDepartmentId());
    }

    /** Course editors work only within the department that offers the course. */
    @Transactional(readOnly = true)
    public void requireCourse(CustomUserDetails user, String courseId) {
        Course course = courseRepository.findById(courseId)
                .orElseThrow(() -> new ResourceNotFoundException("Course", "courseId", courseId));
        requireDepartment(user, course.getDepartment().getDepartmentId());
    }

    /** Students may read only their own records; staff are limited by role checks. */
    public void requireStudent(CustomUserDetails user, UUID studentId) {
        if (user.getRole() == User.Role.STUDENT && !user.getUserId().equals(studentId)) {
            throw new AccessDeniedException("Students can only view their own records");
        }
    }

    private boolean inDepartment(CustomUserDetails user, UUID departmentId) {
        return user.getRole() == User.Role.SYSTEMADMIN
                || departmentId.toString().equals(user.getDepartmentId());
    }

    private boolean is(CustomUserDetails user, User other) {
        return other != null && other.getUserId().equals(user.getUserId());
    }
}
