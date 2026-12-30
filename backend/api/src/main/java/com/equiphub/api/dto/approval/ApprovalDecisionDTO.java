package com.equiphub.api.dto.approval;

import jakarta.validation.constraints.Min;
import jakarta.validation.Valid;
import com.equiphub.api.model.RequestApproval;
import jakarta.validation.constraints.NotNull;
import lombok.*;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ApprovalDecisionDTO {

    @NotNull(message = "Action is required")
    private RequestApproval.ApprovalAction action;

    private String reason;

    private String comments;

    // Optional: if approver wants to modify quantities
    @Valid
    private java.util.List<ItemQuantityModification> itemModifications;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ItemQuantityModification {
        @NotNull(message = "Request item ID is required")
        private Integer requestItemId;

        @NotNull(message = "Approved quantity is required")
        @Min(value = 0, message = "Approved quantity cannot be negative")
        private Integer approvedQuantity;
    }
}
