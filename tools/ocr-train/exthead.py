"""Extended CTC classifier: old rows kept (separate parameter), K new rows appended before the space row.

Class layout (matches PpOcrVocabulary): 0 blank | 1..18708 dict | 18709..18709+K-1 NEW | 18709+K space.
"""
import torch, torch.nn as nn


class ExtHead(nn.Module):
    def __init__(self, old: nn.Linear, k: int, seed=0, init="mean", init_rows=None):
        super().__init__()
        c = old.out_features  # 18710: blank + 18708 + space
        self.c, self.k = c, k
        self.old_w = nn.Parameter(old.weight.detach().clone())
        self.old_b = nn.Parameter(old.bias.detach().clone())
        g = torch.Generator().manual_seed(seed)
        sym_w, sym_b = self.old_w[1:c - 1], self.old_b[1:c - 1]
        if init == "rows" and init_rows is not None:      # explicit [k,192] rows (e.g. teacher-confusion init)
            nw = init_rows.clone()
        else:                                              # mean of the dictionary rows + small noise
            nw = sym_w.mean(0, keepdim=True).repeat(k, 1) + 0.5 * sym_w.std(0) * torch.randn(k, old.in_features, generator=g).to(sym_w.device)
        # low initial bias: new classes must not steal probability from the old ones before they are trained
        self.new_w = nn.Parameter(nw.detach())
        self.new_b = nn.Parameter(torch.full((k,), float(sym_b.min()) - 1.0))

    def full_weight_bias(self):
        c = self.c
        w = torch.cat([self.old_w[:c - 1], self.new_w, self.old_w[c - 1:]], 0)
        b = torch.cat([self.old_b[:c - 1], self.new_b, self.old_b[c - 1:]], 0)
        return w, b

    def forward(self, x):
        w, b = self.full_weight_bias()
        return nn.functional.linear(x, w, b)

    def old_index(self):
        """Index of each ORIGINAL class inside the extended layout (for distillation / comparison)."""
        c, k = self.c, self.k
        return torch.cat([torch.arange(0, c - 1), torch.tensor([c - 1 + k])])

    def to_linear(self):
        w, b = self.full_weight_bias()
        lin = nn.Linear(w.shape[1], w.shape[0])
        lin.weight.data.copy_(w.detach()); lin.bias.data.copy_(b.detach())
        return lin
